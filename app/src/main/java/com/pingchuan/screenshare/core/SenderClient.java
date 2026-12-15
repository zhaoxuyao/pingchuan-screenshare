package com.pingchuan.screenshare.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

/**
 * 发送端握手客户端（纯 Java）。
 *
 * <p>connect() 同步完成：TCP 连接 → 发送 {@code HELLO 1 <nameBase64>\n} → 读取一行响应：
 * <ul>
 *   <li>{@code ACCEPT}：返回 accepted=true，socket 已设置 TCP_NODELAY 且 SoTimeout=0；</li>
 *   <li>{@code BUSY}：accepted=false，原因「对方正在投屏，请稍后再试」；</li>
 *   <li>{@code REJECT <reasonBase64>}：accepted=false，原因「对方拒绝了投屏请求」或「对方拒绝了投屏请求：&lt;reason&gt;」；</li>
 *   <li>连接超时 / 读超时 / 连接失败 / 握手失败：对应中文原因。</li>
 * </ul>
 * 失败时内部关闭 socket，调用方无需清理。</p>
 */
public final class SenderClient {

    /** 握手响应行最大字节数（防恶意对端发送超长行）。 */
    public static final int MAX_RESPONSE_LINE_BYTES = 1024;

    /** connect() 结果。accepted=true 时 socket 非空且 reason 为 null；否则 socket 为 null、reason 为中文原因。 */
    public static final class Result {
        public final boolean accepted;
        public final String reason;
        public final Socket socket;

        public Result(boolean accepted, String reason, Socket socket) {
            this.accepted = accepted;
            this.reason = reason;
            this.socket = socket;
        }

        @Override
        public String toString() {
            return "SenderClient.Result{accepted=" + accepted + ", reason='" + reason
                    + "', socket=" + (socket == null ? "null" : socket.getRemoteSocketAddress()) + "}";
        }
    }

    private SenderClient() {
    }

    /**
     * 连接接收端并完成握手（阻塞）。
     *
     * @param host             接收端 IP 或主机名
     * @param port             接收端 TCP 端口
     * @param deviceName       本机设备名（UTF-8，可为空）
     * @param connectTimeoutMs TCP 连接超时（毫秒；<=0 表示系统默认无限等待，不建议）
     * @param readTimeoutMs    等待 ACCEPT/REJECT/BUSY 的读超时（毫秒；契约建议 12000）
     * @return 结果；accepted=true 时 socket 可交由 ScreenCaptureEngine 使用
     */
    public static Result connect(String host, int port, String deviceName, int connectTimeoutMs, int readTimeoutMs) {
        String target = host == null ? "" : host.trim();
        if (target.isEmpty()) {
            return fail("无法连接：请输入对方设备的 IP 地址或主机名");
        }
        if (port <= 0 || port > 65535) {
            return fail("无法连接：端口号无效（" + port + "）");
        }
        String name = deviceName == null ? "" : deviceName;
        Socket socket = new Socket();
        boolean connected = false;
        try {
            try {
                socket.setTcpNoDelay(true);
            } catch (Exception ignore) {
                // 连接前设置失败不致命，连接后再试一次
            }
            socket.connect(new InetSocketAddress(target, port), Math.max(0, connectTimeoutMs));
            connected = true;
            try {
                socket.setTcpNoDelay(true);
            } catch (Exception ignore) {
                // ignore
            }
            socket.setSoTimeout(Math.max(0, readTimeoutMs));

            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            Protocol.writeLine(out, Protocol.encodeHello(name));

            String line;
            try {
                line = Protocol.readLine(in, MAX_RESPONSE_LINE_BYTES);
            } catch (SocketTimeoutException te) {
                closeQuietly(socket);
                return fail("等待对方允许超时：对方未响应，请确认对方已打开「接收画面」");
            } catch (IOException ioe) {
                closeQuietly(socket);
                return fail("连接已断开：对方中断了握手");
            }
            if (line == null) {
                closeQuietly(socket);
                return fail("连接已断开：对方关闭了连接");
            }
            String resp = line.trim();
            if (Protocol.ACCEPT.equals(resp)) {
                socket.setSoTimeout(0);
                try {
                    socket.setTcpNoDelay(true);
                } catch (Exception ignore) {
                    // ignore
                }
                return new Result(true, null, socket);
            }
            // 非 ACCEPT：先关闭 socket，再返回原因
            closeQuietly(socket);
            if (Protocol.BUSY.equals(resp)) {
                return fail("对方正在投屏，请稍后再试");
            }
            if (resp.equals(Protocol.REJECT) || resp.startsWith(Protocol.REJECT + " ")) {
                String reason = "";
                try {
                    reason = Protocol.parseRejectReason(resp);
                } catch (IllegalArgumentException ignore) {
                    // 拒绝原因 Base64 非法时仍按「被拒绝」处理
                }
                return fail(rejectMessage(reason));
            }
            return fail("握手失败：收到无法识别的响应，请确认双方版本一致");
        } catch (SocketTimeoutException e) {
            closeQuietly(socket);
            return fail("连接超时：请确认对方设备在线且与您在同一 Wi-Fi");
        } catch (ConnectException e) {
            closeQuietly(socket);
            return fail("无法连接：IP 不通或对方未开启接收");
        } catch (UnknownHostException e) {
            closeQuietly(socket);
            return fail("无法连接：找不到该地址，请检查 IP 是否输入正确");
        } catch (NoRouteToHostException e) {
            closeQuietly(socket);
            return fail("无法连接：网络不可达，请检查 Wi-Fi 连接");
        } catch (IOException e) {
            closeQuietly(socket);
            if (connected) {
                return fail("连接已断开：对方中断了连接");
            }
            return fail("无法连接：IP 不通或对方未开启接收");
        } catch (RuntimeException e) {
            closeQuietly(socket);
            return fail("连接失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
    }

    /** 静默关闭 socket（null 安全，忽略异常）。 */
    public static void closeQuietly(Socket s) {
        if (s == null) {
            return;
        }
        try {
            s.close();
        } catch (Exception ignore) {
            // ignore
        }
    }

    private static Result fail(String reason) {
        return new Result(false, reason, null);
    }

    /**
     * 把 REJECT 的原因转成给用户看的完整中文句子。
     * 原因为空 → 「对方拒绝了投屏请求」；原因本身已是「对方拒绝…」句式（如 UI 传入的
     * 「对方拒绝了投屏请求」、「对方已拒绝，请稍后再试」）→ 直接使用（避免重复）；
     * 其它 → 「对方拒绝了投屏请求：<原因>」。
     */
    static String rejectMessage(String reason) {
        String r = reason == null ? "" : reason.trim();
        if (r.isEmpty()) {
            return "对方拒绝了投屏请求";
        }
        if (r.startsWith("对方") && r.contains("拒绝")) {
            return r;
        }
        return "对方拒绝了投屏请求：" + r;
    }
}
