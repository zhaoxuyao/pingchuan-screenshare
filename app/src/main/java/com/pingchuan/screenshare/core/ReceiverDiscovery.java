package com.pingchuan.screenshare.core;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.function.BooleanSupplier;

/**
 * 接收端 UDP 发现应答器（纯 Java）。
 *
 * <p>后台线程绑定 UDP discoveryPort（通常 8988），收到 {@code PINGCHUAN_DISCOVER_V1}
 * （trim 后比较）后向来源单播回复
 * {@code PINGCHUAN_HERE_V1|<nameBase64>|<tcpPort>|<busy 0/1>\n}。</p>
 *
 * <p>绑定失败或运行中网络异常不会崩溃、不会抛出到调用方，也不影响 TCP 接收；
 * 绑定失败仅向 stderr 打一行日志。close() 幂等并等待后台线程退出。</p>
 */
public final class ReceiverDiscovery implements Closeable {

    private static final int SOCKET_TIMEOUT_MS = 400;
    private static final int MAX_REQUEST_BYTES = 1024;

    private final int discoveryPort;
    private final int tcpPort;
    private final String deviceName;
    private final BooleanSupplier busySupplier;

    private final Object lock = new Object();
    private boolean started;
    private volatile boolean closed;
    private DatagramSocket socket;
    private Thread thread;

    /**
     * @param discoveryPort UDP 发现端口（通常 {@link Protocol#DISCOVERY_PORT}）
     * @param tcpPort       接收端 TCP 端口，写入 HERE 回复
     * @param deviceName    设备显示名（UTF-8，可为空）
     * @param busySupplier  是否正在投屏（决定 busy 标志）；可为 null，异常时按 false 处理
     */
    public ReceiverDiscovery(int discoveryPort, int tcpPort, String deviceName, BooleanSupplier busySupplier) {
        this.discoveryPort = discoveryPort;
        this.tcpPort = tcpPort;
        this.deviceName = deviceName == null ? "" : deviceName;
        this.busySupplier = busySupplier;
    }

    /**
     * 启动后台发现线程。幂等；若已 close 则忽略。
     * 绑定端口在后台线程内完成，绑定失败不会抛异常（仅日志），也不影响 TCP 接收。
     */
    public void start() {
        synchronized (lock) {
            if (started || closed) {
                return;
            }
            started = true;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    serve();
                }
            }, "PingChuan-Discovery");
            t.setDaemon(true);
            thread = t;
            try {
                t.start();
            } catch (RuntimeException e) {
                started = false;
                thread = null;
                System.err.println("[ReceiverDiscovery] 无法启动发现线程: " + e);
            }
        }
    }

    private void serve() {
        DatagramSocket s = null;
        try {
            s = new DatagramSocket(null);
            s.setReuseAddress(true);
            s.setBroadcast(true);
            s.bind(new InetSocketAddress(discoveryPort));
            s.setSoTimeout(SOCKET_TIMEOUT_MS);
        } catch (Exception e) {
            if (!closed) {
                System.err.println("[ReceiverDiscovery] 绑定 UDP " + discoveryPort
                        + " 失败，自动发现不可用（不影响 TCP 接收）: " + e.getMessage());
            }
            if (s != null) {
                try {
                    s.close();
                } catch (Exception ignore) {
                    // ignore
                }
            }
            return;
        }
        synchronized (lock) {
            if (closed) {
                try {
                    s.close();
                } catch (Exception ignore) {
                    // ignore
                }
                return;
            }
            socket = s;
        }
        final byte[] buf = new byte[MAX_REQUEST_BYTES];
        try {
            while (!closed) {
                DatagramPacket req = new DatagramPacket(buf, buf.length);
                try {
                    s.receive(req);
                } catch (SocketTimeoutException te) {
                    continue; // 定期醒来检查 closed，避免阻塞在 receive 上
                } catch (IOException ioe) {
                    // socket 被 close() 关闭，或发生不可恢复错误
                    if (closed || s.isClosed()) {
                        break;
                    }
                    continue;
                }
                if (closed) {
                    break;
                }
                String msg = new String(req.getData(), req.getOffset(), req.getLength(),
                        StandardCharsets.UTF_8);
                if (!Protocol.DISCOVER_MAGIC.equals(msg.trim())) {
                    continue; // 非发现请求：忽略
                }
                if (req.getAddress() == null || req.getPort() <= 0) {
                    continue;
                }
                boolean busy = false;
                if (busySupplier != null) {
                    try {
                        busy = busySupplier.getAsBoolean();
                    } catch (RuntimeException e) {
                        busy = false; // UI 回调异常不能拖垮发现线程
                    }
                }
                byte[] reply;
                try {
                    reply = Protocol.encodeHere(deviceName, tcpPort, busy).getBytes(StandardCharsets.UTF_8);
                } catch (IllegalArgumentException e) {
                    continue; // tcpPort 非法等，无法回复
                }
                try {
                    s.send(new DatagramPacket(reply, reply.length, req.getAddress(), req.getPort()));
                } catch (IOException ignore) {
                    // 单个回复失败忽略，继续服务
                }
            }
        } catch (Exception e) {
            // 发现线程绝不向外抛异常
        } finally {
            try {
                s.close();
            } catch (Exception ignore) {
                // ignore
            }
            synchronized (lock) {
                if (socket == s) {
                    socket = null;
                }
            }
        }
    }

    /** 停止发现并释放 UDP 端口；幂等、可从任意线程调用（回调线程调用也不会自锁）。 */
    @Override
    public void close() {
        Thread t;
        DatagramSocket s;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            t = thread;
            s = socket;
            thread = null;
            socket = null;
        }
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignore) {
                // ignore
            }
        }
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try {
                t.join(1200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
