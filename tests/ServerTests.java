package com.pingchuan.screenshare.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.pingchuan.screenshare.core.TestKit.*;

/**
 * ReceiveServer + SenderClient 端到端测试（localhost 真实 TCP）。
 * 审批超时依赖 CoreTests 在加载 ReceiveServer 之前设置的系统属性（默认 1000ms）。
 */
public final class ServerTests {

    private static final String CSD0_A = "csd0-A";
    private static final String CSD1_A = "csd1-A";
    private static final String CSD0_B = "csd0-B-longer";
    private static final String CSD1_B = "";

    private ServerTests() {
    }

    public static void runAll() throws Exception {
        acceptStreamEndAndReconnect();
        busyWhileStreaming();
        busyWhileApprovalPending();
        rejectDuringApproval();
        rejectWithEmptyReason();
        approvalTimeout();
        abruptCloseAtBoundary();
        halfFrameDisconnect();
        protocolErrorsKeepServerAlive();
        videoBeforeConfigIgnored();
        midStreamReconfigure();
        closeWhileApprovalPendingSuppressesCallbacks();
        closeWhileStreamingSuppressesCallbacksAndReleasesPort();
        invalidHelloAndEmptyName();
    }

    // ------------------------------------------------------------------
    // 异步连接助手：SenderClient.connect 会阻塞到 ACCEPT/REJECT/BUSY
    // ------------------------------------------------------------------

    static final class PendingConnect {
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        volatile SenderClient.Result result;
        volatile Throwable error;

        PendingConnect(String host, int port, String name, int connectTimeoutMs, int readTimeoutMs) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        result = SenderClient.connect(host, port, name, connectTimeoutMs, readTimeoutMs);
                    } catch (Throwable e) {
                        error = e;
                    } finally {
                        done.countDown();
                    }
                }
            }, "pending-connect");
            t.setDaemon(true);
            t.start();
        }

        SenderClient.Result await(long ms) throws InterruptedException {
            TestKit.await(done, ms, "SenderClient.connect result");
            if (error != null) {
                throw new AssertionError("SenderClient.connect threw: " + error, error);
            }
            return result;
        }
    }

    // ------------------------------------------------------------------
    // 辅助
    // ------------------------------------------------------------------

    private static ReceiveServer startServer(int port, Recorder rec) throws Exception {
        ReceiveServer server = new ReceiveServer(port, rec);
        server.start();
        await(rec.listening, 5000, "ReceiveServer.onListening");
        if (port != 0) {
            checkEq(port, server.getListeningPort(), "getListeningPort");
        }
        Integer reported = rec.listenPorts.poll(200, TimeUnit.MILLISECONDS);
        check(reported != null && reported == server.getListeningPort(),
                "onListening port " + reported + " matches getListeningPort " + server.getListeningPort());
        return server;
    }

    private static void sendConfig(OutputStream out, int w, int h, String csd0, String csd1) throws IOException {
        // null 表示不携带该 csd（packConfig 内部按空数组处理）
        byte[] payload = Protocol.packConfig(w, h, csd0 == null ? null : utf8(csd0), csd1 == null ? null : utf8(csd1));
        Protocol.writePacket(out, Protocol.TYPE_CONFIG, 0, 0L, payload);
        out.flush();
    }

    private static void sendVideo(OutputStream out, boolean keyframe, long ptsUs, byte[] data) throws IOException {
        Protocol.writePacket(out, Protocol.TYPE_VIDEO, keyframe ? Protocol.FLAG_KEYFRAME : 0, ptsUs, data);
    }

    private static void sendEnd(OutputStream out) throws IOException {
        Protocol.writePacket(out, Protocol.TYPE_END, 0, 0L, new byte[0]);
        out.flush();
    }

    private static String encodeHelloLine(String name) {
        return Protocol.encodeHello(name).trim();
    }

    private static List<String> drainEvents(Recorder rec, int expected, long totalMs) throws InterruptedException {
        List<String> out = new ArrayList<>();
        long deadline = System.currentTimeMillis() + totalMs;
        while (out.size() < expected) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) {
                break;
            }
            String e = rec.events.poll(remain, TimeUnit.MILLISECONDS);
            if (e == null) {
                break;
            }
            out.add(e);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 1) 正常流程：ACCEPT → CONFIG/VIDEO → END → 重连
    // ------------------------------------------------------------------

    static void acceptStreamEndAndReconnect() throws Exception {
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        ReceiveServer server = startServer(port, rec);
        try {
            check(!server.isStreaming(), "not streaming before any client");
            check(server.getSenderName() == null, "sender name null before any client");

            PendingConnect pc = new PendingConnect("127.0.0.1", port, "测试发送端", 5000, 5000);
            ReceiveServer.ApprovalRequest req = rec.awaitApproval(4000);
            checkEq("测试发送端", req.getSenderName(), "approval request sender name");
            check(!server.isStreaming(), "not streaming while approval pending");
            checkEq("测试发送端", server.getSenderName(), "getSenderName while pending");
            check(rec.streamStarted.isEmpty(), "onStreamStarted must not fire before approve");
            check(rec.approvalCount.get() == 1, "exactly one approval request");
            req.approve();
            req.approve(); // 幂等
            req.reject("too late"); // 已决定，无效

            SenderClient.Result r = pc.await(4000);
            check(r.accepted, "handshake accepted: " + r);
            check(r.reason == null, "accepted reason null");
            check(r.socket != null, "accepted socket non-null");
            check(r.socket.getTcpNoDelay(), "TCP_NODELAY set on accepted socket");
            checkEq(0, r.socket.getSoTimeout(), "SoTimeout(0) on accepted socket");
            check(server.isStreaming(), "isStreaming true after ACCEPT");

            Socket socket = r.socket;
            OutputStream out = socket.getOutputStream();
            sendConfig(out, 640, 480, CSD0_A, CSD1_A);
            sendVideo(out, true, 1000L, bytes(0, 0, 0, 1, 0x65, 0xAA));
            sendVideo(out, false, 2000L, bytes(0, 0, 0, 1, 0x41, 0xBB, 0xCC));
            sendEnd(out);
            out.flush();

            checkEq("测试发送端", rec.awaitStreamStarted(3000), "onStreamStarted name");
            ConfigEvent cfg = rec.awaitConfig(3000);
            checkEq(640, cfg.width, "config width");
            checkEq(480, cfg.height, "config height");
            checkArrayEq(utf8(CSD0_A), cfg.csd0, "config csd0");
            checkArrayEq(utf8(CSD1_A), cfg.csd1, "config csd1");
            VideoEvent v1 = rec.awaitVideo(3000);
            checkArrayEq(bytes(0, 0, 0, 1, 0x65, 0xAA), v1.data, "video 1 payload");
            check(v1.keyframe, "video 1 keyframe flag");
            checkEq(1000L, v1.ptsUs, "video 1 pts");
            VideoEvent v2 = rec.awaitVideo(3000);
            checkArrayEq(bytes(0, 0, 0, 1, 0x41, 0xBB, 0xCC), v2.data, "video 2 payload");
            check(!v2.keyframe, "video 2 not keyframe");
            checkEq(2000L, v2.ptsUs, "video 2 pts");

            checkEq("对方已结束投屏", rec.awaitDisconnect(3000), "onDisconnected after END");
            sleep(150);
            check(rec.videos.poll(100, TimeUnit.MILLISECONDS) == null, "no extra video after END");
            check(!server.isStreaming(), "not streaming after END");
            checkEq("测试发送端", server.getSenderName(), "sender name retained after disconnect");
            checkEq(1, rec.disconnectCount.get(), "one disconnect callback");
            // 事件顺序：listen → approval → started → config → video → video → disconnected
            List<String> events = new ArrayList<>();
            String e;
            while ((e = rec.events.poll(100, TimeUnit.MILLISECONDS)) != null) {
                events.add(e);
            }
            checkEq(Arrays.asList("listen:" + port, "approval:测试发送端", "started:测试发送端",
                    "config:640x480", "video", "video", "disconnected:对方已结束投屏"), events,
                    "callback ordering");
            socket.close();

            // 重连（含换发送端名）
            rec.resetSessionState();
            PendingConnect pc2 = new PendingConnect("127.0.0.1", port, "第二台设备", 5000, 5000);
            ReceiveServer.ApprovalRequest req2 = rec.awaitApproval(4000);
            checkEq("第二台设备", req2.getSenderName(), "second session sender name");
            rec.autoApprove = true;
            req2.approve();
            SenderClient.Result r2 = pc2.await(4000);
            check(r2.accepted, "second connection accepted after previous disconnect: " + r2);
            checkEq("第二台设备", rec.awaitStreamStarted(3000), "second stream started name");
            sendConfig(r2.socket.getOutputStream(), 320, 240, "c0", null);
            ConfigEvent cfg2 = rec.awaitConfig(3000);
            checkEq(320, cfg2.width, "second config width");
            checkEq(240, cfg2.height, "second config height");
            check(cfg2.csd1.length == 0, "null csd1 → empty");
            sendEnd(r2.socket.getOutputStream());
            checkEq("对方已结束投屏", rec.awaitDisconnect(3000), "second disconnect");
            r2.socket.close();
        } finally {
            server.close();
        }
    }

    // ------------------------------------------------------------------
    // 2) 投屏中 BUSY
    // ------------------------------------------------------------------

    static void busyWhileStreaming() throws Exception {
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        ReceiveServer server = startServer(port, rec);
        try {
            PendingConnect pc1 = new PendingConnect("127.0.0.1", port, "第一台", 5000, 5000);
            ReceiveServer.ApprovalRequest req = rec.awaitApproval(4000);
            req.approve();
            SenderClient.Result r1 = pc1.await(4000);
            check(r1.accepted, "first accepted: " + r1);
            checkEq("第一台", rec.awaitStreamStarted(3000), "first started");
            sendConfig(r1.socket.getOutputStream(), 640, 480, CSD0_A, CSD1_A);
            r1.socket.getOutputStream().flush();
            rec.awaitConfig(3000);

            // 第二台用 SenderClient：应收到 BUSY 中文原因
            SenderClient.Result busy = SenderClient.connect("127.0.0.1", port, "第二台", 5000, 5000);
            check(!busy.accepted, "second should be rejected as BUSY");
            check(busy.socket == null, "BUSY result has no socket");
            checkContains(busy.reason, "正在投屏", "BUSY reason");
            checkEq("对方正在投屏，请稍后再试", busy.reason, "exact BUSY reason");
            checkEq(1, rec.approvalCount.get(), "busy connection must not create approval request");
            checkEq(0, rec.disconnectCount.get(), "busy connection must not end the active session");
            check(server.isStreaming(), "first session still streaming after BUSY");

            // 原始 socket 也应收到 BUSY 行
            String line = rawHello(port, encodeHelloLine("第三台"));
            check(line != null, "raw busy gets a line");
            checkEq("BUSY", line.trim(), "raw BUSY line");
            checkEq(1, rec.approvalCount.get(), "still only one approval request");
            check(server.isStreaming(), "still streaming");

            // 第一台继续发送并正常结束
            VideoEvent v = null;
            sendVideo(r1.socket.getOutputStream(), true, 500L, bytes(1, 2, 3));
            r1.socket.getOutputStream().flush();
            v = rec.awaitVideo(3000);
            checkArrayEq(bytes(1, 2, 3), v.data, "first client's video still delivered");
            sendEnd(r1.socket.getOutputStream());
            checkEq("对方已结束投屏", rec.awaitDisconnect(3000), "first ends normally");
            check(!server.isStreaming(), "not streaming after first ends");
            r1.socket.close();

            // 空闲后第三台可正常连接
            rec.resetSessionState();
            PendingConnect pc3 = new PendingConnect("127.0.0.1", port, "第三台", 5000, 5000);
            ReceiveServer.ApprovalRequest req3 = rec.awaitApproval(4000);
            checkEq("第三台", req3.getSenderName(), "third approval after busy ended");
            req3.approve();
            SenderClient.Result r3 = pc3.await(4000);
            check(r3.accepted, "third accepted: " + r3);
            checkEq("第三台", rec.awaitStreamStarted(3000), "third started");
            r3.socket.close();
            // 客户端直接关闭 → 服务器感知 EOF
            checkEq("对方已断开连接", rec.awaitDisconnect(3000), "third abrupt close at boundary");
        } finally {
            server.close();
        }
    }

    // ------------------------------------------------------------------
    // 3) 审批等待期间 BUSY
    // ------------------------------------------------------------------

    static void busyWhileApprovalPending() throws Exception {
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        ReceiveServer server = startServer(port, rec);
        try {
            PendingConnect pc1 = new PendingConnect("127.0.0.1", port, "先到", 5000, 5000);
            ReceiveServer.ApprovalRequest req = rec.awaitApproval(4000);
            checkEq(1, rec.approvalCount.get(), "one approval pending");

            SenderClient.Result busy = SenderClient.connect("127.0.0.1", port, "后到", 5000, 5000);
            check(!busy.accepted, "second rejected BUSY while first awaits approval");
            checkEq("对方正在投屏，请稍后再试", busy.reason, "BUSY reason while pending");
            checkEq(1, rec.approvalCount.get(), "no approval request for busy second");
            checkEq(0, rec.disconnectCount.get(), "busy second must not disconnect first");
            checkEq("先到", req.getSenderName(), "first approval untouched");

            req.reject("先拒绝");
            SenderClient.Result r1 = pc1.await(4000);
            check(!r1.accepted, "first rejected");
            checkEq("对方拒绝了投屏请求：先拒绝", r1.reason, "first sender sees reject reason");
            checkEq("已拒绝对方的投屏请求", rec.awaitDisconnect(3000), "first disconnect reason after reject");
            check(!server.isStreaming(), "not streaming after reject");

            // 被拒后立即可以重新连接
            rec.resetSessionState();
            PendingConnect pc2 = new PendingConnect("127.0.0.1", port, "后来者", 5000, 5000);
            ReceiveServer.ApprovalRequest req2 = rec.awaitApproval(4000);
            checkEq("后来者", req2.getSenderName(), "second approval after reject");
            req2.approve();
            SenderClient.Result r2 = pc2.await(4000);
            check(r2.accepted, "accepted after reject: " + r2);
            checkEq("后来者", rec.awaitStreamStarted(3000), "started after reject");
            r2.socket.close();
            checkEq("对方已断开连接", rec.awaitDisconnect(3000), "disconnect after reconnected client closes");
        } finally {
            server.close();
        }
    }

    // ------------------------------------------------------------------
    // 4) 拒绝（自定义原因 / 空原因）
    // ------------------------------------------------------------------

    static void rejectDuringApproval() throws Exception {
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        ReceiveServer server = startServer(port, rec);
        try {
            PendingConnect pc = new PendingConnect("127.0.0.1", port, "被拒设备", 5000, 5000);
            ReceiveServer.ApprovalRequest req = rec.awaitApproval(4000);
            check(server.getListeningPort() == port, "still listening");
            req.reject("我现在不方便");
            req.reject("第二次无效");
            req.approve();

            SenderClient.Result r = pc.await(4000);
            check(!r.accepted, "rejected");
            check(r.socket == null, "rejected result has no socket");
            check(!r.reason.contains("第二次"), "first decision wins");
            checkEq("对方拒绝了投屏请求：我现在不方便", r.reason, "reject reason surfaced");
            checkEq("已拒绝对方的投屏请求", rec.awaitDisconnect(3000), "onDisconnected after reject");
            check(!server.isStreaming(), "not streaming after reject");
            check(rec.streamStarted.isEmpty(), "no stream started on reject");
            check(rec.configs.isEmpty() && rec.videos.isEmpty(), "no media after reject");
            checkEq(1, rec.approvalCount.get(), "one approval request");
            check(rec.errors.isEmpty(), "no onError: " + rec.errors);
        } finally {
            server.close();
        }
    }

    static void rejectWithEmptyReason() throws Exception {
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        ReceiveServer server = startServer(port, rec);
        try {
            // null 原因 → 服务器使用默认原因「对方拒绝了投屏请求」
            PendingConnect pc = new PendingConnect("127.0.0.1", port, "空原因", 5000, 5000);
            ReceiveServer.ApprovalRequest req = rec.awaitApproval(4000);
            req.reject(null);
            SenderClient.Result r = pc.await(4000);
            check(!r.accepted, "rejected with null reason");
            checkEq("对方拒绝了投屏请求", r.reason, "null reason → default wording");
            checkEq("已拒绝对方的投屏请求", rec.awaitDisconnect(3000), "disconnect after null-reason reject");

            // 空白原因 → 同样默认原因
            rec.resetSessionState();
            PendingConnect pc2 = new PendingConnect("127.0.0.1", port, "空白原因", 5000, 5000);
            ReceiveServer.ApprovalRequest req2 = rec.awaitApproval(4000);
            req2.reject("   ");
            SenderClient.Result r2 = pc2.await(4000);
            check(!r2.accepted, "rejected with blank reason");
            checkEq("对方拒绝了投屏请求", r2.reason, "blank reason → default wording");
            checkEq("已拒绝对方的投屏请求", rec.awaitDisconnect(3000), "disconnect after blank-reason reject");
        } finally {
            server.close();
        }
    }

    // ------------------------------------------------------------------
    // 5) 审批超时（30s 正常；测试用系统属性覆盖为 1s）
    // ------------------------------------------------------------------

    static void approvalTimeout() throws Exception {
        long timeout = ReceiveServer.APPROVAL_TIMEOUT_MS;
        check(timeout >= 100L && timeout <= 30000L, "approval timeout in sane range: " + timeout);
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        ReceiveServer server = startServer(port, rec);
        try {
            PendingConnect pc = new PendingConnect("127.0.0.1", port, "超时设备", 5000, 5000);
            ReceiveServer.ApprovalRequest req = rec.awaitApproval(4000);
            long t0 = System.currentTimeMillis();
            SenderClient.Result r = pc.await(timeout + 5000);
            long elapsed = System.currentTimeMillis() - t0;
            check(elapsed >= timeout - 150, "timeout waited approximately the configured time: " + elapsed
                    + "ms (timeout " + timeout + "ms)");
            check(elapsed < timeout + 4000, "timeout did not wait much longer than configured: " + elapsed);
            check(!r.accepted, "timed-out request rejected");
            checkEq("对方拒绝了投屏请求：请求超时", r.reason, "sender message on timeout");
            checkEq("投屏请求超时，已自动拒绝", rec.awaitDisconnect(3000), "onDisconnected on timeout");
            check(req.isDecided(), "request decided after timeout");
            req.approve(); // 超时后无效
            sleep(100);
            check(rec.disconnectCount.get() == 1, "exactly one disconnect after timeout");
            check(!server.isStreaming(), "not streaming after timeout");
            check(rec.errors.isEmpty(), "no onError: " + rec.errors);

            // 超时后服务器仍可接受新连接
            rec.resetSessionState();
            PendingConnect pc2 = new PendingConnect("127.0.0.1", port, "超时后", 5000, 5000);
            ReceiveServer.ApprovalRequest req2 = rec.awaitApproval(4000);
            checkEq("超时后", req2.getSenderName(), "approval after timeout");
            req2.approve();
            SenderClient.Result r2 = pc2.await(4000);
            check(r2.accepted, "accepted after timeout: " + r2);
            checkEq("超时后", rec.awaitStreamStarted(3000), "started after timeout");
            r2.socket.close();
        } finally {
            server.close();
        }
    }

    // ------------------------------------------------------------------
    // 6) 投屏中异常断开（帧边界 / 半截帧）
    // ------------------------------------------------------------------

    static void abruptCloseAtBoundary() throws Exception {
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        rec.autoApprove = true;
        ReceiveServer server = startServer(port, rec);
        try {
            PendingConnect pc = new PendingConnect("127.0.0.1", port, "异常断开", 5000, 5000);
            SenderClient.Result r = pc.await(4000);
            check(r.accepted, "accepted: " + r);
            checkEq("异常断开", rec.awaitStreamStarted(3000), "started");
            OutputStream out = r.socket.getOutputStream();
            sendConfig(out, 640, 480, CSD0_A, null);
            sendVideo(out, true, 100L, bytes(1, 2));
            out.flush();
            rec.awaitConfig(3000);
            rec.awaitVideo(3000);
            r.socket.close(); // 帧边界处直接关闭，不发 END
            checkEq("对方已断开连接", rec.awaitDisconnect(3000), "EOF at frame boundary");
            check(!server.isStreaming(), "not streaming after abrupt close");
            checkEq(1, rec.disconnectCount.get(), "one disconnect");
            sleep(100);
            check(rec.videos.poll(100, TimeUnit.MILLISECONDS) == null, "no video after close");
            check(rec.errors.isEmpty(), "no onError: " + rec.errors);
        } finally {
            server.close();
        }
    }

    static void halfFrameDisconnect() throws Exception {
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        rec.autoApprove = true;
        ReceiveServer server = startServer(port, rec);
        try {
            try (Socket s = rawConnect(port, encodeHelloLine("半帧"), "ACCEPT", 3000)) {
                checkEq("半帧", rec.awaitStreamStarted(3000), "started");
                OutputStream out = s.getOutputStream();
                sendConfig(out, 640, 480, CSD0_A, null);
                out.flush();
                rec.awaitConfig(3000);
                // 半截帧：完整帧头 + 声明 100 字节 payload，实际只发 10 字节后关闭
                out.write(rawHeader(100, Protocol.TYPE_VIDEO, Protocol.FLAG_KEYFRAME, 0, 50L));
                out.write(new byte[10]);
                out.flush();
            }
            checkEq("连接中断：对方已断开连接", rec.awaitDisconnect(3000), "half frame → EOF disconnect");
            check(!server.isStreaming(), "not streaming after half frame");
            check(rec.videos.isEmpty(), "half frame must not be delivered as video");
            check(rec.errors.isEmpty(), "no onError: " + rec.errors);

            // 半截帧后服务器恢复可用
            rec.resetSessionState();
            SenderClient.Result r = SenderClient.connect("127.0.0.1", port, "重连", 5000, 5000);
            check(r.accepted, "accepted after half-frame session: " + r);
            r.socket.close();
            rec.awaitStreamStarted(3000);
            rec.awaitDisconnect(3000);
        } finally {
            server.close();
        }
    }

    // ------------------------------------------------------------------
    // 7) 协议错误：畸形长度 / 未知类型 / 非法 CONFIG，之后仍可接受连接
    // ------------------------------------------------------------------

    static void protocolErrorsKeepServerAlive() throws Exception {
        int port = freeTcpPort();

        // (a) 非法长度（> MAX_PAYLOAD）
        {
            int srvPort = port;
            Recorder rec = new Recorder();
            rec.autoApprove = true;
            ReceiveServer server = startServer(srvPort, rec);
            try {
                try (Socket s = rawConnect(srvPort, encodeHelloLine("畸形长度"), "ACCEPT", 3000)) {
                    checkEq("畸形长度", rec.awaitStreamStarted(3000), "started");
                    OutputStream out = s.getOutputStream();
                    sendConfig(out, 640, 480, CSD0_A, null);
                    out.write(rawHeader(Protocol.MAX_PAYLOAD + 1, Protocol.TYPE_VIDEO, 0, 0, 0L));
                    out.flush();
                    checkEq("协议错误：非法 payload 长度: 8388609（允许 0..8388608）", rec.awaitDisconnect(3000),
                            "oversized length disconnect");
                    check(rec.videos.isEmpty(), "no video for oversized length");
                }
                // 服务器继续接受新连接
                rec.resetSessionState();
                PendingConnect pc = new PendingConnect("127.0.0.1", srvPort, "继续", 5000, 5000);
                SenderClient.Result r = pc.await(4000);
                check(r.accepted, "server still accepts after oversized length: " + r);
                r.socket.close();
                rec.awaitStreamStarted(3000);
                rec.awaitDisconnect(3000);
            } finally {
                server.close();
            }
        }

        // (b) 未知帧类型
        {
            Recorder rec = new Recorder();
            rec.autoApprove = true;
            ReceiveServer server = startServer(port, rec);
            try {
                try (Socket s = rawConnect(port, encodeHelloLine("未知类型"), "ACCEPT", 3000)) {
                    checkEq("未知类型", rec.awaitStreamStarted(3000), "started");
                    OutputStream out = s.getOutputStream();
                    sendConfig(out, 640, 480, CSD0_A, null);
                    out.write(rawHeader(0, 99, 0, 0, 0L));
                    out.flush();
                    checkEq("协议错误：未知帧类型: 99", rec.awaitDisconnect(3000), "unknown type disconnect");
                }
                rec.resetSessionState();
                SenderClient.Result r = SenderClient.connect("127.0.0.1", port, "继续2", 5000, 5000);
                check(r.accepted, "server still accepts after unknown type: " + r);
                r.socket.close();
                rec.awaitStreamStarted(3000);
                rec.awaitDisconnect(3000);
            } finally {
                server.close();
            }
        }

        // (c) 非法 CONFIG 载荷（长度不足）
        {
            Recorder rec = new Recorder();
            rec.autoApprove = true;
            ReceiveServer server = startServer(port, rec);
            try {
                try (Socket s = rawConnect(port, encodeHelloLine("坏配置"), "ACCEPT", 3000)) {
                    checkEq("坏配置", rec.awaitStreamStarted(3000), "started");
                    OutputStream out = s.getOutputStream();
                    byte[] badCfg = bytes(0, 0, 0, 1, 0, 0);
                    out.write(rawHeader(badCfg.length, Protocol.TYPE_CONFIG, 0, 0, 0L));
                    out.write(badCfg);
                    out.flush();
                    String d = rec.awaitDisconnect(3000);
                    checkStartsWith(d, "协议错误：", "bad CONFIG → protocol error");
                    check(rec.configs.isEmpty(), "bad CONFIG not delivered");
                }
                check(rec.errors.isEmpty(), "protocol error goes through onDisconnected only: " + rec.errors);
            } finally {
                server.close();
            }
        }
    }

    // ------------------------------------------------------------------
    // 8) CONFIG 之前的 VIDEO 被忽略
    // ------------------------------------------------------------------

    static void videoBeforeConfigIgnored() throws Exception {
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        rec.autoApprove = true;
        ReceiveServer server = startServer(port, rec);
        try {
            try (Socket s = rawConnect(port, encodeHelloLine("先视频"), "ACCEPT", 3000)) {
                checkEq("先视频", rec.awaitStreamStarted(3000), "started");
                OutputStream out = s.getOutputStream();
                sendVideo(out, true, 10L, bytes(9, 9, 9));
                sendVideo(out, false, 20L, bytes(8, 8));
                out.flush();
                // 等服务器读完这两帧，再发 CONFIG + VIDEO
                sendConfig(out, 480, 640, CSD0_A, CSD1_A);
                sendVideo(out, true, 30L, bytes(7, 7, 7, 7));
                out.flush();
                ConfigEvent cfg = rec.awaitConfig(3000);
                checkEq(480, cfg.width, "config width");
                checkEq(640, cfg.height, "config height");
                VideoEvent v = rec.awaitVideo(3000);
                checkArrayEq(bytes(7, 7, 7, 7), v.data, "only video after CONFIG delivered");
                checkEq(30L, v.ptsUs, "delivered video pts");
                check(rec.videos.poll(150, TimeUnit.MILLISECONDS) == null, "pre-CONFIG videos dropped");
                sendEnd(out);
                checkEq("对方已结束投屏", rec.awaitDisconnect(3000), "end");
            }
            check(rec.videosAfterDisconnect.get() == 0, "no video callbacks after disconnect");
            check(rec.errors.isEmpty(), "no onError: " + rec.errors);
        } finally {
            server.close();
        }
    }

    // ------------------------------------------------------------------
    // 9) 投屏中重配置（旋转）：两次 CONFIG 都被按序送达
    // ------------------------------------------------------------------

    static void midStreamReconfigure() throws Exception {
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        rec.autoApprove = true;
        ReceiveServer server = startServer(port, rec);
        try {
            try (Socket s = rawConnect(port, encodeHelloLine("旋转设备"), "ACCEPT", 3000)) {
                checkEq("旋转设备", rec.awaitStreamStarted(3000), "started");
                OutputStream out = s.getOutputStream();
                sendConfig(out, 576, 1280, CSD0_A, CSD1_A);
                sendVideo(out, true, 100L, bytes(1, 1, 1));
                sendConfig(out, 1280, 576, CSD0_B, CSD1_B);
                sendVideo(out, true, 200L, bytes(2, 2, 2));
                sendEnd(out);
                out.flush();

                ConfigEvent c1 = rec.awaitConfig(3000);
                checkEq(576, c1.width, "first config width");
                checkEq(1280, c1.height, "first config height");
                checkArrayEq(utf8(CSD0_A), c1.csd0, "first config csd0");
                checkArrayEq(utf8(CSD1_A), c1.csd1, "first config csd1");
                VideoEvent v1 = rec.awaitVideo(3000);
                checkArrayEq(bytes(1, 1, 1), v1.data, "first video");
                ConfigEvent c2 = rec.awaitConfig(3000);
                checkEq(1280, c2.width, "second config width");
                checkEq(576, c2.height, "second config height");
                checkArrayEq(utf8(CSD0_B), c2.csd0, "second config csd0");
                check(c2.csd1.length == 0, "second config empty csd1");
                VideoEvent v2 = rec.awaitVideo(3000);
                checkArrayEq(bytes(2, 2, 2), v2.data, "second video");
                checkEq("对方已结束投屏", rec.awaitDisconnect(3000), "end");

                List<String> events = new ArrayList<>();
                String e;
                while ((e = rec.events.poll(50, TimeUnit.MILLISECONDS)) != null) {
                    events.add(e);
                }
                // 允许 listen 事件已被 startServer 消耗掉一部分？startServer 只 poll listenPorts，不消费 events。
                List<String> expected = Arrays.asList("listen:" + port, "approval:旋转设备", "started:旋转设备",
                        "config:576x1280", "video", "config:1280x576", "video",
                        "disconnected:对方已结束投屏");
                checkEq(expected, events, "mid-stream reconfig event order");
            }
            check(rec.configs.isEmpty(), "no extra config after END");
            check(rec.videos.poll(100, TimeUnit.MILLISECONDS) == null, "no extra video after END");
        } finally {
            server.close();
        }
    }

    // ------------------------------------------------------------------
    // 10) close()：不再回调、取消审批、释放端口
    // ------------------------------------------------------------------

    static void closeWhileApprovalPendingSuppressesCallbacks() throws Exception {
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        ReceiveServer server = startServer(port, rec);
        PendingConnect pc = new PendingConnect("127.0.0.1", port, "等待审批", 5000, 5000);
        ReceiveServer.ApprovalRequest req = rec.awaitApproval(4000);
        check(!req.isDecided(), "pending before close");
        server.close();
        server.close(); // 幂等
        check(req.isDecided(), "pending approval cancelled by close()");
        SenderClient.Result r = pc.await(4000);
        check(!r.accepted, "client not accepted after server close");
        checkContains(r.reason, "连接已断开", "client sees handshake interruption: " + r.reason);
        sleep(800);
        checkEq(0, rec.disconnectCount.get(), "onDisconnected must not fire after close()");
        check(rec.errors.isEmpty(), "onError must not fire after close(): " + rec.errors);
        check(!server.isStreaming(), "not streaming after close");
        checkEq("等待审批", server.getSenderName(), "getSenderName retains last value after close");

        // 端口已释放，可立即重新绑定
        Recorder rec2 = new Recorder();
        ReceiveServer server2 = new ReceiveServer(port, rec2);
        server2.start();
        try {
            await(rec2.listening, 4000, "second server listening on released port");
            checkEq(port, server2.getListeningPort(), "rebound same port");
        } finally {
            server2.close();
        }
    }

    static void closeWhileStreamingSuppressesCallbacksAndReleasesPort() throws Exception {
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        ReceiveServer server = startServer(port, rec);
        PendingConnect pc = new PendingConnect("127.0.0.1", port, "关闭时投屏中", 5000, 5000);
        ReceiveServer.ApprovalRequest req = rec.awaitApproval(4000);
        req.approve();
        SenderClient.Result r = pc.await(4000);
        check(r.accepted, "accepted: " + r);
        checkEq("关闭时投屏中", rec.awaitStreamStarted(3000), "started");
        OutputStream out = r.socket.getOutputStream();
        sendConfig(out, 640, 480, CSD0_A, null);
        sendVideo(out, true, 1L, bytes(5, 5));
        out.flush();
        rec.awaitConfig(3000);
        rec.awaitVideo(3000);
        check(server.isStreaming(), "streaming before close");

        server.close();
        check(!server.isStreaming(), "not streaming immediately after close");
        sleep(700);
        checkEq(0, rec.disconnectCount.get(), "no onDisconnected after close while streaming");
        checkEq(0, rec.videosAfterDisconnect.get(), "no onVideo after close");
        check(rec.errors.isEmpty(), "no onError after close: " + rec.errors);

        // 客户端应能感知服务器关闭：读返回 EOF（或连接重置）
        r.socket.setSoTimeout(2000);
        boolean closedSeen;
        try {
            InputStream in = r.socket.getInputStream();
            // 可能残余可读字节都在帧边界，客户端此时不应有未读数据
            int b = in.read();
            closedSeen = b == -1;
        } catch (IOException e) {
            closedSeen = true;
        }
        check(closedSeen, "client sees EOF/reset after server.close()");
        r.socket.close();
        check(rec.errors.isEmpty(), "still no onError: " + rec.errors);

        // 同一端口重绑
        Recorder rec3 = new Recorder();
        ReceiveServer server3 = new ReceiveServer(port, rec3);
        server3.start();
        try {
            await(rec3.listening, 4000, "rebind closed port");
            checkEq(port, server3.getListeningPort(), "rebound port");
        } finally {
            server3.close();
        }
    }

    // ------------------------------------------------------------------
    // 11) 非法 HELLO / 空名 / 未发 HELLO 即断开
    // ------------------------------------------------------------------

    static void invalidHelloAndEmptyName() throws Exception {
        int port = freeTcpPort();
        Recorder rec = new Recorder();
        ReceiveServer server = startServer(port, rec);
        try {
            // 不支持的版本
            String line = rawHello(port, "HELLO 2 YQ==");
            check(line != null && line.trim().startsWith("REJECT"), "bad version → REJECT: " + line);
            checkEq("无效的连接请求", Protocol.parseRejectReason(line.trim()), "reject reason for bad version");
            checkEq("握手失败：无效的连接请求", rec.awaitDisconnect(3000), "onDisconnected for bad version");

            // 非 HELLO 垃圾
            String line2 = rawHello(port, "GET / HTTP/1.1");
            check(line2 != null && line2.trim().startsWith("REJECT"), "garbage → REJECT: " + line2);
            checkEq("无效的连接请求", Protocol.parseRejectReason(line2.trim()), "reject reason for garbage");
            checkEq("握手失败：无效的连接请求", rec.awaitDisconnect(3000), "onDisconnected for garbage");

            // 未发 HELLO 即断开
            Socket s = new Socket("127.0.0.1", port);
            s.setSoTimeout(3000);
            s.getOutputStream().flush();
            s.close();
            checkEq("对方已断开连接", rec.awaitDisconnect(3000), "EOF before HELLO");

            // 空设备名 → 「未知设备」
            PendingConnect pc = new PendingConnect("127.0.0.1", port, "", 5000, 5000);
            ReceiveServer.ApprovalRequest req = rec.awaitApproval(4000);
            checkEq("未知设备", req.getSenderName(), "empty name → 未知设备");
            checkEq("未知设备", server.getSenderName(), "getSenderName for empty name");
            req.approve();
            SenderClient.Result r = pc.await(4000);
            check(r.accepted, "empty-name client accepted: " + r);
            checkEq("未知设备", rec.awaitStreamStarted(3000), "onStreamStarted empty name");
            sendEnd(r.socket.getOutputStream());
            checkEq("对方已结束投屏", rec.awaitDisconnect(3000), "empty-name session ends");
            r.socket.close();

            // 仅空白设备名
            PendingConnect pc2 = new PendingConnect("127.0.0.1", port, "   ", 5000, 5000);
            ReceiveServer.ApprovalRequest req2 = rec.awaitApproval(4000);
            checkEq("未知设备", req2.getSenderName(), "blank name → 未知设备");
            req2.reject("不接");
            SenderClient.Result r2 = pc2.await(4000);
            check(!r2.accepted, "blank-name client rejected");
            checkEq("已拒绝对方的投屏请求", rec.awaitDisconnect(3000), "blank-name reject disconnect");

            check(rec.errors.isEmpty(), "no onError: " + rec.errors);
            check(!server.isStreaming(), "not streaming at end");
        } finally {
            server.close();
        }
    }
}
