package com.pingchuan.screenshare.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 主机测试公共工具：断言、等待、端口获取、ReceiveServer 记录型回调。
 */
public final class TestKit {

    private TestKit() {
    }

    // ------------------------------------------------------------------
    // 断言
    // ------------------------------------------------------------------

    public static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    public static void checkEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " — expected: <" + expected + "> but was: <" + actual + ">");
        }
    }

    public static void checkEq(long expected, long actual, String msg) {
        if (expected != actual) {
            throw new AssertionError(msg + " — expected: <" + expected + "> but was: <" + actual + ">");
        }
    }

    public static void checkArrayEq(byte[] expected, byte[] actual, String msg) {
        if (expected == null ? actual != null : !java.util.Arrays.equals(expected, actual)) {
            throw new AssertionError(msg + " — byte arrays differ (expected "
                    + (expected == null ? "null" : expected.length + " bytes") + ", actual "
                    + (actual == null ? "null" : actual.length + " bytes") + ")");
        }
    }

    public static void checkContains(String haystack, String needle, String msg) {
        if (haystack == null || !haystack.contains(needle)) {
            throw new AssertionError(msg + " — expected <" + haystack + "> to contain <" + needle + ">");
        }
    }

    public static void checkStartsWith(String actual, String prefix, String msg) {
        if (actual == null || !actual.startsWith(prefix)) {
            throw new AssertionError(msg + " — expected <" + actual + "> to start with <" + prefix + ">");
        }
    }

    public static void checkThrows(Class<? extends Throwable> type, ThrowingRunnable r, String msg) {
        try {
            r.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) {
                return;
            }
            throw new AssertionError(msg + " — expected " + type.getSimpleName() + " but got "
                    + t.getClass().getSimpleName() + ": " + t.getMessage(), t);
        }
        throw new AssertionError(msg + " — expected " + type.getSimpleName() + " but nothing was thrown");
    }

    public interface ThrowingRunnable {
        void run() throws Exception;
    }

    // ------------------------------------------------------------------
    // 端口 / 字节工具
    // ------------------------------------------------------------------

    public static int freeTcpPort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0)) {
            ss.setReuseAddress(true);
            return ss.getLocalPort();
        }
    }

    public static int freeUdpPort() throws IOException {
        try (DatagramSocket s = new DatagramSocket(0)) {
            s.setReuseAddress(true);
            return s.getLocalPort();
        }
    }

    public static byte[] bytes(int... values) {
        byte[] b = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            b[i] = (byte) values[i];
        }
        return b;
    }

    public static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.write(p, 0, p.length);
        }
        return out.toByteArray();
    }

    /** 独立实现的大端帧头构造（不依赖 Protocol，用于畸形/兼容性测试）。 */
    public static byte[] rawHeader(int payloadLength, int type, int flags, int reserved, long ptsUs) {
        return new byte[]{
                (byte) (payloadLength >>> 24), (byte) (payloadLength >>> 16),
                (byte) (payloadLength >>> 8), (byte) payloadLength,
                (byte) type,
                (byte) flags,
                (byte) (reserved >>> 8), (byte) reserved,
                (byte) (ptsUs >>> 56), (byte) (ptsUs >>> 48), (byte) (ptsUs >>> 40), (byte) (ptsUs >>> 32),
                (byte) (ptsUs >>> 24), (byte) (ptsUs >>> 16), (byte) (ptsUs >>> 8), (byte) ptsUs
        };
    }

    public static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void await(CountDownLatch latch, long ms, String what) {
        try {
            if (!latch.await(ms, TimeUnit.MILLISECONDS)) {
                throw new AssertionError("timeout waiting for " + what);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted waiting for " + what);
        }
    }

    // ------------------------------------------------------------------
    // 记录型 ReceiveServer.Callback
    // ------------------------------------------------------------------

    public static final class ConfigEvent {
        public final int width;
        public final int height;
        public final byte[] csd0;
        public final byte[] csd1;

        ConfigEvent(int width, int height, byte[] csd0, byte[] csd1) {
            this.width = width;
            this.height = height;
            this.csd0 = csd0;
            this.csd1 = csd1;
        }

        @Override
        public String toString() {
            return "Config(" + width + "x" + height + ")";
        }
    }

    public static final class VideoEvent {
        public final byte[] data;
        public final boolean keyframe;
        public final long ptsUs;

        VideoEvent(byte[] data, boolean keyframe, long ptsUs) {
            this.data = data;
            this.keyframe = keyframe;
            this.ptsUs = ptsUs;
        }

        @Override
        public String toString() {
            return "Video(" + (data == null ? 0 : data.length) + " bytes, key=" + keyframe + ", pts=" + ptsUs + ")";
        }
    }

    public static final class Recorder implements ReceiveServer.Callback {
        public final BlockingQueue<Integer> listenPorts = new ArrayBlockingQueue<>(8);
        public final BlockingQueue<ReceiveServer.ApprovalRequest> approvals = new ArrayBlockingQueue<>(32);
        public final BlockingQueue<String> streamStarted = new ArrayBlockingQueue<>(32);
        public final BlockingQueue<ConfigEvent> configs = new ArrayBlockingQueue<>(64);
        public final BlockingQueue<VideoEvent> videos = new ArrayBlockingQueue<>(512);
        public final BlockingQueue<String> disconnects = new ArrayBlockingQueue<>(32);
        public final CopyOnWriteArrayList<String> errors = new CopyOnWriteArrayList<>();
        public final BlockingQueue<String> events = new ArrayBlockingQueue<>(512);
        public final AtomicInteger approvalCount = new AtomicInteger();
        public final AtomicInteger disconnectCount = new AtomicInteger();
        public final AtomicInteger streamStartedCount = new AtomicInteger();
        public final CountDownLatch listening = new CountDownLatch(1);
        public final CountDownLatch firstApproval = new CountDownLatch(1);
        public final AtomicReference<ReceiveServer.ApprovalRequest> lastApproval = new AtomicReference<>();
        public final AtomicInteger videosAfterDisconnect = new AtomicInteger();
        public volatile boolean disconnected;
        public volatile boolean autoApprove;
        public volatile boolean autoReject;
        public volatile String autoRejectReason = "自动拒绝";

        private void event(String e) {
            events.offer(e);
        }

        @Override
        public void onListening(int port) {
            listenPorts.offer(port);
            event("listen:" + port);
            listening.countDown();
        }

        @Override
        public void onApprovalRequest(ReceiveServer.ApprovalRequest request) {
            approvalCount.incrementAndGet();
            lastApproval.set(request);
            approvals.offer(request);
            event("approval:" + request.getSenderName());
            firstApproval.countDown();
            if (autoApprove) {
                request.approve();
            } else if (autoReject) {
                request.reject(autoRejectReason);
            }
        }

        @Override
        public void onStreamStarted(String senderName) {
            streamStartedCount.incrementAndGet();
            streamStarted.offer(senderName == null ? "" : senderName);
            event("started:" + senderName);
        }

        @Override
        public void onConfig(int width, int height, byte[] csd0, byte[] csd1) {
            configs.offer(new ConfigEvent(width, height, csd0, csd1));
            event("config:" + width + "x" + height);
        }

        @Override
        public void onVideo(byte[] data, boolean keyframe, long ptsUs) {
            if (disconnected) {
                videosAfterDisconnect.incrementAndGet();
            }
            videos.offer(new VideoEvent(data, keyframe, ptsUs));
            event("video");
        }

        @Override
        public void onDisconnected(String reason) {
            disconnected = true;
            disconnectCount.incrementAndGet();
            disconnects.offer(reason == null ? "" : reason);
            event("disconnected:" + reason);
        }

        @Override
        public void onError(String message) {
            errors.add(message == null ? "" : message);
            event("error:" + message);
        }

        public ReceiveServer.ApprovalRequest awaitApproval(long ms) throws InterruptedException {
            ReceiveServer.ApprovalRequest r = approvals.poll(ms, TimeUnit.MILLISECONDS);
            if (r == null) {
                throw new AssertionError("timeout waiting for approval request");
            }
            return r;
        }

        public ConfigEvent awaitConfig(long ms) throws InterruptedException {
            ConfigEvent c = configs.poll(ms, TimeUnit.MILLISECONDS);
            if (c == null) {
                throw new AssertionError("timeout waiting for config");
            }
            return c;
        }

        public VideoEvent awaitVideo(long ms) throws InterruptedException {
            VideoEvent v = videos.poll(ms, TimeUnit.MILLISECONDS);
            if (v == null) {
                throw new AssertionError("timeout waiting for video");
            }
            return v;
        }

        public String awaitDisconnect(long ms) throws InterruptedException {
            String d = disconnects.poll(ms, TimeUnit.MILLISECONDS);
            if (d == null) {
                throw new AssertionError("timeout waiting for onDisconnected");
            }
            return d;
        }

        public String awaitStreamStarted(long ms) throws InterruptedException {
            String s = streamStarted.poll(ms, TimeUnit.MILLISECONDS);
            if (s == null) {
                throw new AssertionError("timeout waiting for onStreamStarted");
            }
            return s;
        }

        public void resetSessionState() {
            disconnected = false;
            videos.clear();
            configs.clear();
            streamStarted.clear();
            disconnects.clear();
        }
    }

    // ------------------------------------------------------------------
    // 原始 socket 辅助
    // ------------------------------------------------------------------

    /** 直接向服务器发 HELLO 并读响应行（绕过 SenderClient，用于畸形/底层测试）。 */
    public static String rawHello(int port, String helloLine) throws IOException {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(5000);
            s.setTcpNoDelay(true);
            Protocol.writeLine(s.getOutputStream(), helloLine);
            return Protocol.readLine(s.getInputStream(), 4096);
        }
    }

    public static Socket rawConnect(int port, String helloLine, String expectResponse, int soTimeoutMs) throws IOException {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(soTimeoutMs);
        s.setTcpNoDelay(true);
        Protocol.writeLine(s.getOutputStream(), helloLine);
        String resp = Protocol.readLine(s.getInputStream(), 4096);
        if (!expectResponse.equals(resp == null ? null : resp.trim())) {
            s.close();
            throw new AssertionError("handshake failed: expected <" + expectResponse + "> got <" + resp + ">");
        }
        return s;
    }

    public static String readLine(InputStream in, int max) throws IOException {
        return Protocol.readLine(in, max);
    }

    public static void writeAll(OutputStream out, byte[] data) throws IOException {
        out.write(data);
        out.flush();
    }

    public static String utf8(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    public static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @SuppressWarnings("unused")
    private static InetAddress loopback() throws IOException {
        return InetAddress.getByName("127.0.0.1");
    }
}
