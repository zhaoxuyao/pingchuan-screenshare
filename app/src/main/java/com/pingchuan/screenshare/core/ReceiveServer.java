package com.pingchuan.screenshare.core;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 接收端网络服务（纯 Java，不含解码）：监听 TCP、行握手、审批、分包与回调。
 *
 * <p>线程模型：
 * <ul>
 *   <li>1 个 accept 线程（{@code PingChuan-Recv-Accept}）负责 bind / accept；绑定失败通过
 *       {@link Callback#onError(String)} 上报，并允许再次调用 {@link #start()} 重试。</li>
 *   <li>每个会话 1 个会话线程（{@code PingChuan-Recv-Session}）按顺序执行：HELLO → 审批（≤30s）→
 *       ACCEPT/REJECT → 二进制帧循环 → onDisconnected。一次只处理一个会话（单客户端）。</li>
 *   <li>所有回调都在上述后台线程触发，绝不持有内部锁；回调实现应快速返回（UI 请自行 post 到主线程）。</li>
 * </ul>
 *
 * <p>BUSY：当已有会话（握手/等待审批/投屏中）时，新的 TCP 连接会立刻收到 {@code BUSY\n} 并被关闭，
 * 不会触发 onApprovalRequest / onDisconnected，也不影响当前会话。正在处理的会话结束后 accept 线程继续接受新连接。</p>
 *
 * <p>回调语义（一次会话内）：
 * <ul>
 *   <li>onApprovalRequest → 用户 {@link ApprovalRequest#approve()} / {@link ApprovalRequest#reject(String)}
 *       或 30 秒超时；本地拒绝/超时会写回 REJECT 并回调 onDisconnected（「已拒绝对方的投屏请求」/
 *       「投屏请求超时，已自动拒绝」）。</li>
 *   <li>ACCEPT → onStreamStarted → onConfig / onVideo（按到达顺序）→ 结束。</li>
 *   <li>VIDEO 在本次会话尚未收到合法 CONFIG 之前会被忽略（发送端正常总是先发 CONFIG）。</li>
 *   <li>onDisconnected 每个会话最多一次：对端关闭「对方已断开连接」、半截帧「连接中断：对方已断开连接」、
 *       对端 END「对方已结束投屏」、协议错误「协议错误：…」、连接异常「连接异常：…」、握手失败
 *       「握手失败：无效的连接请求」、握手超时「握手超时：对方未发送连接请求」。</li>
 *   <li>{@link #close()} 之后不再触发任何回调（含 onDisconnected / onError）；正在等待的审批会被取消，
 *       REJECT 不再写出。</li>
 * </ul>
 * </p>
 */
public final class ReceiveServer implements Closeable {

    /** 审批等待上限（毫秒）。可用系统属性 {@code pingchuan.core.approvalTimeoutMs} 覆盖（测试用，范围 100..600000）。 */
    public static final long APPROVAL_TIMEOUT_MS = readApprovalTimeout();

    /** 审批默认超时（毫秒）。 */
    public static final long DEFAULT_APPROVAL_TIMEOUT_MS = 30000L;

    private static final int ACCEPT_POLL_MS = 500;
    private static final int HANDSHAKE_READ_TIMEOUT_MS = 15000;
    private static final int MAX_HELLO_LINE_BYTES = 1024;
    private static final int ACCEPT_BACKLOG = 50;

    /** 接收端回调。除注明外均在后台线程触发。 */
    public interface Callback {
        /** 开始监听（后台线程）；port 为实际监听端口。 */
        void onListening(int port);

        /** 收到发送端投屏请求（后台线程）；UI 需 post 到主线程弹窗，并调用 approve()/reject()。 */
        void onApprovalRequest(ApprovalRequest request);

        /** 已发送 ACCEPT，投屏开始（后台线程）。 */
        void onStreamStarted(String senderName);

        /** 收到 CONFIG（后台线程）；宽高/csd 为解析后的值（运行中可能再次回调，表示需要重配解码器）。 */
        void onConfig(int width, int height, byte[] csd0, byte[] csd1);

        /** 收到 VIDEO 帧（后台线程）；data 为本帧 H.264 Annex-B access unit 原始字节。 */
        void onVideo(byte[] data, boolean keyframe, long ptsUs);

        /** 一次会话结束（后台线程）；之后继续 accept 新连接。close() 后不再回调。 */
        void onDisconnected(String reason);

        /** 监听失败等错误（后台线程）。 */
        void onError(String message);
    }

    /**
     * 一次投屏审批请求。approve()/reject() 线程安全且幂等：只有第一次生效，超时或关闭后调用无效。
     */
    public static final class ApprovalRequest {
        static final int PENDING = 0;
        static final int APPROVED = 1;
        static final int REJECTED = 2;

        private final String senderName;
        private int decision = PENDING;
        private String rejectReason = "";
        private boolean timedOut;

        ApprovalRequest(String senderName) {
            this.senderName = senderName == null ? "" : senderName;
        }

        /** 发送端设备名（已去除空白；空名显示为「未知设备」）。 */
        public String getSenderName() {
            return senderName;
        }

        /** 允许投屏。仅第一次决定生效；重复调用或已拒绝/超时后调用无效果。 */
        public void approve() {
            synchronized (this) {
                if (decision == PENDING) {
                    decision = APPROVED;
                    rejectReason = "";
                    notifyAll();
                }
            }
        }

        /**
         * 拒绝投屏。仅第一次决定生效。reason 为空时使用「对方拒绝了投屏请求」。
         * 调用后服务器会写回 REJECT 再关闭该连接，并回调 onDisconnected。
         */
        public void reject(String reason) {
            synchronized (this) {
                if (decision == PENDING) {
                    decision = REJECTED;
                    String r = reason == null ? "" : reason.trim();
                    rejectReason = r.isEmpty() ? "对方拒绝了投屏请求" : r;
                    notifyAll();
                }
            }
        }

        /** 服务器 close() 时取消等待中的请求（不写出 REJECT）。 */
        synchronized void cancelForClose() {
            if (decision == PENDING) {
                decision = REJECTED;
                rejectReason = "服务已关闭";
                notifyAll();
            }
        }

        /**
         * 等待用户决定，最多 timeoutMs 毫秒。超时自动置为拒绝（原因「请求超时」）。
         *
         * @return APPROVED 或 REJECTED
         */
        synchronized int awaitDecision(long timeoutMs) {
            long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMs);
            while (decision == PENDING) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0L) {
                    decision = REJECTED;
                    rejectReason = "请求超时";
                    timedOut = true;
                    break;
                }
                try {
                    wait(remain);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    decision = REJECTED;
                    rejectReason = "已取消";
                    break;
                }
            }
            return decision;
        }

        synchronized String getRejectReason() {
            return rejectReason;
        }

        synchronized boolean isTimedOut() {
            return timedOut;
        }

        /** 是否已有决定（允许/拒绝/超时/关闭）。 */
        public synchronized boolean isDecided() {
            return decision != PENDING;
        }

        @Override
        public String toString() {
            synchronized (this) {
                return "ApprovalRequest{sender='" + senderName + "', decision=" + decision + "}";
            }
        }
    }

    private final int tcpPort;
    private final Callback callback;
    private final Object lock = new Object();

    /** close() 已调用（之后不再回调）。 */
    private volatile boolean closed;
    /** 已启动（并允许监听失败后重置为 false 以便重试）。guarded by lock。 */
    private boolean started;

    private volatile ServerSocket serverSocket;
    private volatile Thread acceptThread;
    private volatile Thread sessionThread;
    private volatile Socket currentSocket;
    private final AtomicBoolean sessionActive = new AtomicBoolean(false);

    /** 已 ACCEPT 且连接存活。 */
    private volatile boolean streaming;
    private volatile ApprovalRequest pendingRequest;
    private volatile String senderName;
    private volatile int listeningPort = -1;

    public ReceiveServer(int tcpPort, Callback callback) {
        this.tcpPort = tcpPort;
        this.callback = callback;
    }

    // ---------------------------------------------------------------------
    // 生命周期
    // ---------------------------------------------------------------------

    /** 启动监听（非阻塞）。幂等：已启动或已 close 时忽略；监听失败后可再次调用重试。 */
    public void start() {
        Thread t;
        synchronized (lock) {
            if (started || closed) {
                return;
            }
            started = true;
            t = new Thread(new Runnable() {
                @Override
                public void run() {
                    runAccept();
                }
            }, "PingChuan-Recv-Accept");
            t.setDaemon(true);
            acceptThread = t;
            try {
                t.start();
            } catch (RuntimeException e) {
                started = false;
                acceptThread = null;
                t = null;
                // 在锁外上报（回调可能调用 close()）
                final String msg = "无法启动监听线程：" + describe(e);
                reportErrorLater(msg);
                return;
            }
        }
    }

    /** 当前是否正在投屏：已发送 ACCEPT 且连接仍存活。 */
    public boolean isStreaming() {
        Socket s = currentSocket;
        return streaming && !closed && s != null && !s.isClosed() && s.isConnected();
    }

    /** 当前/最近一次发送端名称；尚无发送端时为 null（连接期间为当前发送端名，断开后保留最近值）。 */
    public String getSenderName() {
        return senderName;
    }

    /** 实际监听端口；尚未成功监听时为 -1。 */
    public int getListeningPort() {
        return listeningPort;
    }

    /**
     * 停止监听 + 关闭当前连接 + 取消等待中的审批；幂等。
     * close() 之后不再回调 UI（onDisconnected/onError 等一律不触发），正在进行的回调由调用方自行处理。
     */
    @Override
    public void close() {
        Thread at;
        ServerSocket ss;
        Socket cs;
        ApprovalRequest req;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            streaming = false;
            started = false;
            ss = serverSocket;
            serverSocket = null;
            at = acceptThread;
            cs = currentSocket;
            req = pendingRequest;
        }
        if (req != null) {
            req.cancelForClose();
        }
        if (cs != null) {
            closeQuietly(cs);
        }
        if (ss != null) {
            closeQuietly(ss);
        }
        Thread self = Thread.currentThread();
        if (at != null && at != self) {
            at.interrupt();
            joinQuietly(at, 1500);
        }
        // 重新读取：accept 线程可能在 close 置位前刚启动了会话线程
        Thread st;
        synchronized (lock) {
            st = sessionThread;
            if (acceptThread == at) {
                acceptThread = null;
            }
        }
        if (st != null && st != self) {
            st.interrupt();
            joinQuietly(st, 1500);
        }
        synchronized (lock) {
            if (sessionThread == st) {
                sessionThread = null;
            }
        }
    }

    // ---------------------------------------------------------------------
    // accept 线程
    // ---------------------------------------------------------------------

    private void runAccept() {
        ServerSocket ss;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(tcpPort), ACCEPT_BACKLOG);
            ss.setSoTimeout(ACCEPT_POLL_MS);
        } catch (Exception e) {
            boolean report;
            synchronized (lock) {
                report = !closed;
                if (acceptThread == Thread.currentThread()) {
                    acceptThread = null;
                }
                if (!closed) {
                    started = false; // 允许再次 start() 重试
                }
            }
            if (report) {
                reportError("无法监听端口 " + tcpPort + "：" + describeBindError(e, tcpPort));
            }
            return;
        }
        final int actualPort = ss.getLocalPort();
        synchronized (lock) {
            if (closed) {
                closeQuietly(ss);
                return;
            }
            serverSocket = ss;
            listeningPort = actualPort;
        }
        if (!closed) {
            if (callback != null) {
                try {
                    callback.onListening(actualPort);
                } catch (RuntimeException e) {
                    reportError("处理监听回调异常：" + describe(e));
                }
            }
        }
        try {
            while (!closed) {
                Socket s;
                try {
                    s = ss.accept();
                } catch (SocketTimeoutException te) {
                    continue; // 定期醒来检查 closed
                } catch (IOException e) {
                    if (closed) {
                        break;
                    }
                    reportError("监听中断：" + describe(e));
                    break;
                }
                if (closed) {
                    closeQuietly(s);
                    break;
                }
                handleNewConnection(s);
            }
        } finally {
            synchronized (lock) {
                if (serverSocket == ss) {
                    serverSocket = null;
                }
                if (!closed && acceptThread == Thread.currentThread()) {
                    acceptThread = null;
                    started = false; // 异常退出后允许重试
                }
            }
            closeQuietly(ss);
        }
    }

    private void handleNewConnection(Socket s) {
        if (!sessionActive.compareAndSet(false, true)) {
            // 已有会话（握手/等待审批/投屏中）：直接回复 BUSY 并关闭，不读取 HELLO，避免被慢连接阻塞 accept 线程
            try {
                s.setTcpNoDelay(true);
                Protocol.writeLine(s.getOutputStream(), Protocol.encodeBusy());
            } catch (Exception ignore) {
                // 对端可能已断开
            }
            closeQuietly(s);
            return;
        }
        currentSocket = s;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runSession();
            }
        }, "PingChuan-Recv-Session");
        t.setDaemon(true);
        synchronized (lock) {
            if (closed) {
                sessionActive.set(false);
                currentSocket = null;
                closeQuietly(s);
                return;
            }
            sessionThread = t;
        }
        try {
            t.start();
        } catch (RuntimeException e) {
            sessionActive.set(false);
            currentSocket = null;
            synchronized (lock) {
                if (sessionThread == t) {
                    sessionThread = null;
                }
            }
            closeQuietly(s);
            reportError("无法启动会话线程：" + describe(e));
        }
    }

    // ---------------------------------------------------------------------
    // 会话线程：HELLO → 审批 → ACCEPT/REJECT → 帧循环
    // ---------------------------------------------------------------------

    private void runSession() {
        Socket s = currentSocket;
        if (s == null) {
            finishSession();
            return;
        }
        try {
            try {
                s.setTcpNoDelay(true);
            } catch (Exception ignore) {
                // ignore
            }
            try {
                s.setSoTimeout(HANDSHAKE_READ_TIMEOUT_MS);
            } catch (Exception ignore) {
                // ignore
            }
            InputStream in;
            OutputStream out;
            try {
                in = s.getInputStream();
                out = s.getOutputStream();
            } catch (IOException ioe) {
                if (!closed) {
                    emitDisconnected("连接异常：" + describe(ioe));
                }
                return;
            }

            // 1) 读 HELLO 行（按字节读到 '\n'，不预读后续二进制数据）
            String helloLine;
            try {
                helloLine = Protocol.readLine(in, MAX_HELLO_LINE_BYTES);
            } catch (SocketTimeoutException te) {
                emitDisconnected("握手超时：对方未发送连接请求");
                return;
            } catch (IOException ioe) {
                if (!closed) {
                    emitDisconnected("连接已断开：对方中断了连接");
                }
                return;
            }
            if (closed) {
                return;
            }
            if (helloLine == null) {
                emitDisconnected("对方已断开连接");
                return;
            }

            // 2) 解析 HELLO
            String name;
            try {
                name = Protocol.decodeHelloName(helloLine);
            } catch (IllegalArgumentException bad) {
                try {
                    Protocol.writeLine(out, Protocol.encodeReject("无效的连接请求"));
                } catch (IOException ignore) {
                    // 对端已断开
                }
                emitDisconnected("握手失败：无效的连接请求");
                return;
            }
            String display = name.trim().isEmpty() ? "未知设备" : name.trim();
            senderName = display;

            // 3) 请求审批（≤30s）
            ApprovalRequest req = new ApprovalRequest(display);
            pendingRequest = req;
            if (closed) {
                req.cancelForClose();
                pendingRequest = null;
                return;
            }
            if (callback != null) {
                try {
                    callback.onApprovalRequest(req);
                } catch (RuntimeException e) {
                    reportError("处理投屏请求回调异常：" + describe(e));
                }
            }
            if (closed) {
                req.cancelForClose();
                pendingRequest = null;
                return;
            }
            int decision = req.awaitDecision(APPROVAL_TIMEOUT_MS);
            pendingRequest = null;
            if (closed) {
                return;
            }

            // 4) 写出决定
            if (decision == ApprovalRequest.APPROVED) {
                try {
                    Protocol.writeLine(out, Protocol.encodeAccept());
                } catch (IOException e) {
                    if (!closed) {
                        emitDisconnected("发送 ACCEPT 失败：对方已断开连接");
                    }
                    return;
                }
                if (closed) {
                    return;
                }
                streaming = true;
                if (callback != null) {
                    try {
                        callback.onStreamStarted(display);
                    } catch (RuntimeException e) {
                        reportError("处理开始投屏回调异常：" + describe(e));
                    }
                }
                if (closed) {
                    return;
                }
                try {
                    s.setSoTimeout(0); // 投屏期间不设读超时（对端断开由 EOF 感知）
                } catch (Exception ignore) {
                    // ignore
                }
                packetLoop(s, in);
            } else {
                String rejectReason = req.getRejectReason();
                String sendReason = (rejectReason == null || rejectReason.isEmpty())
                        ? "对方拒绝了投屏请求" : rejectReason;
                try {
                    Protocol.writeLine(out, Protocol.encodeReject(sendReason));
                } catch (IOException ignore) {
                    // 对端可能已关闭；仍回调 onDisconnected 让 UI 收尾
                }
                if (!closed) {
                    emitDisconnected(req.isTimedOut() ? "投屏请求超时，已自动拒绝" : "已拒绝对方的投屏请求");
                }
            }
        } catch (RuntimeException e) {
            // 兜底：任何未预期异常都不能杀死 accept 循环
            if (!closed) {
                reportError("会话处理异常：" + describe(e));
                emitDisconnected("连接异常：" + describe(e));
            }
        } finally {
            finishSession();
        }
    }

    private void finishSession() {
        Socket s = currentSocket;
        streaming = false;
        pendingRequest = null;
        currentSocket = null;
        closeQuietly(s);
        synchronized (lock) {
            if (sessionThread == Thread.currentThread()) {
                sessionThread = null;
            }
        }
        sessionActive.set(false);
    }

    private void packetLoop(Socket s, InputStream in) {
        boolean configSeen = false;
        while (!closed) {
            Protocol.Packet p;
            try {
                p = Protocol.readPacket(in);
            } catch (Protocol.ProtocolException pe) {
                emitDisconnected("协议错误：" + describe(pe));
                return;
            } catch (EOFException eof) {
                emitDisconnected("连接中断：对方已断开连接");
                return;
            } catch (SocketTimeoutException te) {
                continue; // SoTimeout=0 时不会发生；防御性处理
            } catch (SocketException se) {
                if (closed || s.isClosed()) {
                    return;
                }
                emitDisconnected("对方已断开连接");
                return;
            } catch (IOException ioe) {
                if (closed) {
                    return;
                }
                emitDisconnected("连接异常：" + describe(ioe));
                return;
            }
            if (p == null) {
                emitDisconnected("对方已断开连接");
                return;
            }
            if (closed) {
                return;
            }
            switch (p.type) {
                case Protocol.TYPE_CONFIG: {
                    Protocol.ConfigPayload cfg;
                    try {
                        cfg = Protocol.parseConfig(p.payload);
                    } catch (IllegalArgumentException bad) {
                        emitDisconnected("协议错误：" + describe(bad));
                        return;
                    }
                    configSeen = true;
                    if (callback != null) {
                        try {
                            callback.onConfig(cfg.width, cfg.height, cfg.csd0, cfg.csd1);
                        } catch (RuntimeException e) {
                            reportError("处理配置数据回调异常：" + describe(e));
                        }
                    }
                    break;
                }
                case Protocol.TYPE_VIDEO: {
                    if (!configSeen) {
                        break; // CONFIG 之前的 VIDEO 直接忽略
                    }
                    boolean keyframe = (p.flags & Protocol.FLAG_KEYFRAME) != 0;
                    if (callback != null) {
                        try {
                            callback.onVideo(p.payload, keyframe, p.ptsUs);
                        } catch (RuntimeException e) {
                            reportError("处理视频数据回调异常：" + describe(e));
                        }
                    }
                    break;
                }
                case Protocol.TYPE_END: {
                    emitDisconnected("对方已结束投屏");
                    return;
                }
                default: {
                    // 正常情况下未知类型已被 Protocol.readPacket 拒绝；此分支仅作防御，措辞与 Protocol 保持一致
                    emitDisconnected("协议错误：未知帧类型: " + p.type);
                    return;
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // 回调辅助（绝不持锁调用外部代码）
    // ---------------------------------------------------------------------

    private void emitDisconnected(String reason) {
        if (closed) {
            return;
        }
        streaming = false;
        if (callback == null) {
            return;
        }
        try {
            callback.onDisconnected(reason == null ? "连接已断开" : reason);
        } catch (RuntimeException e) {
            reportError("处理断开回调异常：" + describe(e));
        }
    }

    private void reportError(String message) {
        if (closed) {
            return;
        }
        if (callback == null) {
            return;
        }
        try {
            callback.onError(message);
        } catch (RuntimeException ignore) {
            // 回调自身异常不能再向外抛
        }
    }

    /** start() 持锁期间无法安全调用回调时的延迟上报（新线程中触发，保持「回调在后台线程」约定）。 */
    private void reportErrorLater(final String message) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                reportError(message);
            }
        }, "PingChuan-Recv-Error");
        t.setDaemon(true);
        try {
            t.start();
        } catch (RuntimeException ignore) {
            // 极端情况下（无法创建线程）只能丢弃
        }
    }

    // ---------------------------------------------------------------------
    // 内部工具
    // ---------------------------------------------------------------------

    private static long readApprovalTimeout() {
        long def = DEFAULT_APPROVAL_TIMEOUT_MS;
        try {
            String v = System.getProperty("pingchuan.core.approvalTimeoutMs");
            if (v != null) {
                long n = Long.parseLong(v.trim());
                if (n >= 100L && n <= 600000L) {
                    return n;
                }
            }
        } catch (Exception ignore) {
            // 使用默认值
        }
        return def;
    }

    private static String describeBindError(Exception e, int port) {
        if (e instanceof BindException) {
            return "端口 " + port + " 已被占用或不可用（" + safeMessage(e) + "）";
        }
        return safeMessage(e);
    }

    private static String describe(Throwable t) {
        if (t == null) {
            return "未知错误";
        }
        String m = t.getMessage();
        if (m == null || m.trim().isEmpty()) {
            return t.getClass().getSimpleName();
        }
        return m;
    }

    private static String safeMessage(Throwable t) {
        return describe(t);
    }

    private static void closeQuietly(Closeable c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (Exception ignore) {
            // ignore
        }
    }

    private static void joinQuietly(Thread t, long ms) {
        try {
            t.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
