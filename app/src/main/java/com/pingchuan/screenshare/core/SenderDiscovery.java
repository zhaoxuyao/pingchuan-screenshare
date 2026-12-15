package com.pingchuan.screenshare.core;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

/**
 * 发送端设备发现（纯 Java）。
 *
 * <p>scan() 阻塞运行：立即发送一次 {@code PINGCHUAN_DISCOVER_V1}，之后每 ~800ms 重发；
 * 目标包括 255.255.255.255、各网卡子网广播地址以及 127.0.0.1（本机回环自测）。
 * 收集 {@code PINGCHUAN_HERE_V1|...} 回复并按 host:port 去重，按 name 排序返回。
 * 任何网络异常都在内部吞掉，不向调用方抛出。</p>
 */
public final class SenderDiscovery {

    /** 重发间隔（毫秒）。 */
    public static final long RESEND_INTERVAL_MS = 800L;
    private static final int RECEIVE_POLL_MS = 150;
    private static final int MAX_REPLY_BYTES = 2048;

    private final int discoveryPort;
    private final int tcpPort;

    /**
     * @param discoveryPort UDP 发现端口（通常 {@link Protocol#DISCOVERY_PORT}）
     * @param tcpPort       接收端 TCP 端口（通常 {@link Protocol#TCP_PORT}；仅用于本地记录/兜底）
     */
    public SenderDiscovery(int discoveryPort, int tcpPort) {
        this.discoveryPort = discoveryPort;
        this.tcpPort = tcpPort;
    }

    /** 本实例配置的 TCP 端口。 */
    public int getTcpPort() {
        return tcpPort;
    }

    /**
     * 阻塞扫描 durationMs 毫秒，返回按设备名排序的去重设备列表（网络异常时返回已发现部分，绝不抛异常）。
     * durationMs <= 0 时仍会发送一次发现请求但不等待回复。
     */
    public List<DiscoveredDevice> scan(int durationMs) {
        if (tcpPort < 0 || tcpPort > 65535) {
            // 配置非法也不抛异常：仍可发现设备，只是 tcpPort 仅供参考
        }
        final Map<String, DiscoveredDevice> found = new LinkedHashMap<String, DiscoveredDevice>();
        final long duration = Math.max(0, durationMs);
        final long deadline = System.currentTimeMillis() + duration;
        DatagramSocket socket = null;
        try {
            if (discoveryPort < 1 || discoveryPort > 65535) {
                return new ArrayList<DiscoveredDevice>();
            }
            socket = new DatagramSocket();
            socket.setBroadcast(true);
            List<InetAddress> targets = collectTargets();
            final byte[] ping = Protocol.encodeDiscover().getBytes(StandardCharsets.UTF_8);
            final byte[] buf = new byte[MAX_REPLY_BYTES];
            long nextSendAt = 0L;
            while (true) {
                long now = System.currentTimeMillis();
                if (now >= nextSendAt) {
                    sendToAll(socket, ping, targets);
                    nextSendAt = now + RESEND_INTERVAL_MS;
                }
                if (now >= deadline) {
                    break;
                }
                int waitMs = (int) Math.max(1L, Math.min((long) RECEIVE_POLL_MS, deadline - now));
                try {
                    socket.setSoTimeout(waitMs);
                    DatagramPacket reply = new DatagramPacket(buf, buf.length);
                    socket.receive(reply);
                    String line = new String(reply.getData(), reply.getOffset(), reply.getLength(),
                            StandardCharsets.UTF_8);
                    Protocol.Here here = Protocol.parseHere(line);
                    InetAddress addr = reply.getAddress();
                    if (addr == null) {
                        continue;
                    }
                    String host = addr.getHostAddress();
                    if (host == null || host.isEmpty()) {
                        continue;
                    }
                    String key = host + ":" + here.port;
                    found.put(key, new DiscoveredDevice(here.name, host, here.port, here.busy));
                } catch (SocketTimeoutException te) {
                    // 轮询超时：继续下一轮（检查是否到截止时间 / 是否该重发）
                } catch (IllegalArgumentException bad) {
                    // 回复格式非法：忽略该包，继续收集
                }
            }
        } catch (Exception e) {
            // 网络异常内部吞掉，返回已发现的结果
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignore) {
                    // ignore
                }
            }
        }
        List<DiscoveredDevice> result = new ArrayList<DiscoveredDevice>(found.values());
        Collections.sort(result, new Comparator<DiscoveredDevice>() {
            @Override
            public int compare(DiscoveredDevice a, DiscoveredDevice b) {
                int c = a.name.compareTo(b.name);
                if (c != 0) {
                    return c;
                }
                c = a.host.compareTo(b.host);
                if (c != 0) {
                    return c;
                }
                return Integer.compare(a.port, b.port);
            }
        });
        return result;
    }

    private void sendToAll(DatagramSocket socket, byte[] ping, List<InetAddress> targets) {
        for (InetAddress target : targets) {
            try {
                socket.send(new DatagramPacket(ping, ping.length, target, discoveryPort));
            } catch (Exception ignore) {
                // 某个目标（如无对应网卡的广播地址）发送失败不影响其它目标
            }
        }
    }

    /** 收集广播目标：255.255.255.255、各网卡子网广播地址、127.0.0.1（去重、保序）。 */
    private List<InetAddress> collectTargets() {
        LinkedHashSet<InetAddress> targets = new LinkedHashSet<InetAddress>();
        try {
            targets.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignore) {
            // ignore
        }
        try {
            targets.add(InetAddress.getByName("127.0.0.1"));
        } catch (Exception ignore) {
            // ignore
        }
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis != null) {
                while (nis.hasMoreElements()) {
                    NetworkInterface ni = nis.nextElement();
                    try {
                        if (ni == null || !ni.isUp()) {
                            continue;
                        }
                        List<InterfaceAddress> addrs = ni.getInterfaceAddresses();
                        if (addrs == null) {
                            continue;
                        }
                        for (InterfaceAddress ia : addrs) {
                            if (ia == null) {
                                continue;
                            }
                            InetAddress b = ia.getBroadcast();
                            if (b != null) {
                                targets.add(b);
                            }
                        }
                    } catch (Exception ignore) {
                        // 单个网卡枚举失败不影响其它网卡
                    }
                }
            }
        } catch (Exception ignore) {
            // ignore
        }
        return new ArrayList<InetAddress>(targets);
    }
}
