package com.pingchuan.screenshare.core;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;
import android.view.Surface;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * H.264 解码器（Android MediaCodec → Surface）。仅 Android 可用，不参与主机 JVM 测试。
 *
 * <p>线程模型：一个独立的输出 drain 线程（{@code PingChuan-VideoDrain}）持续
 * {@code dequeueOutputBuffer} + {@code releaseOutputBuffer(index, true)}，与网络线程上的
 * {@link #feed} 完全解耦，避免「输入缓冲满等待输出释放」的死锁。</p>
 *
 * <p>线程归属（与 CONTRACT §4.5 一致）：
 * <ul>
 *   <li>{@link #setSurface(Surface)}：主线程。新增/替换/移除 Surface 时在后台重建 codec（保存的 csd 可直接用于重建）。</li>
 *   <li>{@link #configure(int, int, byte[], byte[])}：网络线程。保存参数并（后台）重建 codec；
 *       {@code onVideoSizeChanged} 在 configure 返回前立即回调（主线程 handler 会 post 到 UI 线程）。</li>
 *   <li>{@link #feed(byte[], boolean, long)}：网络线程。同步送入一帧（必要时短暂等待输入缓冲）；未配置或已 reset 时直接丢弃。</li>
 *   <li>{@link #reset()}：释放当前 codec，保留 surface/listener；之后到达的旧数据被丢弃直到下一次 configure。</li>
 *   <li>{@link #release()}：释放 codec 与 surface 引用，之后所有方法为空操作。</li>
 * </ul>
 * 所有 MediaCodec 调用都串行化在内部锁内，且不会在持锁时调用外部 Listener（防止与 UI 线程死锁）。
 * 任何解码异常都不会崩溃应用，只通过 {@link Listener#onError(String)} 报告。</p>
 */
public final class VideoDecoder implements Closeable {

    private static final String TAG = "VideoDecoder";
    private static final String MIME = "video/avc";
    private static final long DRAIN_IDLE_WAIT_MS = 10;
    private static final long FEED_WAIT_MS = 5;

    /** 解码器回调（均在后台线程触发，UI 需自行 post 到主线程）。 */
    public interface Listener {
        /** 配置的宽高（configure 时立即回调；MainActivity 通过 handler post 到 UI 线程）。 */
        void onVideoSizeChanged(int width, int height);

        /** 解码相关错误（中文描述，可直接展示或仅记日志）。 */
        void onError(String message);
    }

    private final Listener listener;

    /**
     * 锁顺序（需要同时持有时）：<b>formatLock → codecLock</b>，codecLock 永远在最内层。
     * formatLock 只保护配置字段（configured / cfgWidth / cfgHeight / cfgCsd0 / cfgCsd1）；
     * codecLock 保护 codec 及全部运行时状态（released / surface / codecBuildFailed 等）。
     * 任何只持 codecLock 的路径都不得再去获取 formatLock，避免与 configure/reset/release/rebuildLoop 反转死锁。
     */
    private final Object codecLock = new Object();
    private final Object formatLock = new Object();

    private final LinkedBlockingQueue<MediaCodec.BufferInfo> spareInfos = new LinkedBlockingQueue<MediaCodec.BufferInfo>();

    private MediaCodec codec;
    /** 受 codecLock 保护；volatile 使无锁的快速状态检查（如日志/早退）也能看到最新值。 */
    private volatile boolean codecBuildFailed;
    private volatile boolean released;
    private boolean surfaceValid;
    /** 当前正在使用的 Surface 引用（setSurface(null) 时清空，configure 只在非空时启用）。 */
    private Surface surface;

    /**
     * 已保存的配置（formatLock 保护）。configured=true 表示已收到过 configure 且尚未被 reset。
     * 注意：所有对 configured 的写入也都持有 codecLock，feed() 在 codecLock 内直接读取，
     * 因此这里不需要（也不能）先持 codecLock 再取 formatLock。
     */
    private volatile boolean configured;
    private int cfgWidth;
    private int cfgHeight;
    private byte[] cfgCsd0;
    private byte[] cfgCsd1;

    /** 每次 configure/reset/release 递增；后台重建线程用其判断保存的参数是否已过期。 */
    private final AtomicLong configGeneration = new AtomicLong();
    private final AtomicBoolean rebuildScheduled = new AtomicBoolean(false);
    private final AtomicBoolean drainRunning = new AtomicBoolean(false);
    /** feed 在配置就绪前的最长等待预算（毫秒）；每次成功提交后重置。 */
    private final AtomicLong feedBudgetMs = new AtomicLong(0);
    private volatile Thread drainThread;
    private volatile Thread rebuildThread;
    /** 最近一次尝试构建所对应的 configGeneration（用于关闭「重建线程退出瞬间又有新 configure」的竞态窗口）。 */
    private volatile long lastAttemptGeneration = -1L;

    /**
     * 是否在等待当前解码器的首个关键帧（codecLock 保护）。
     * 关键帧送入之前绝不把 P 帧送进解码器：否则解码器输入缓冲会被占满，等关键帧到达时反而
     * dequeue 不到输入缓冲而被丢弃，导致永远无法解码（实测黑屏、反复 "drop keyframe"）。
     */
    private boolean awaitingKeyframe = true;
    /** 尚未送入解码器的关键帧（codec 未就绪/输入缓冲暂不可用），最多保留最新一个（codecLock 保护）。 */
    private byte[] pendingKeyframe;
    private long pendingKeyframePts;
    /** 暂存关键帧的大小上限，防止异常大帧占用内存。 */
    private static final int MAX_PENDING_KEYFRAME_BYTES = 4 * 1024 * 1024;

    public VideoDecoder(Listener listener) {
        this.listener = listener;
    }

    // ---------------------------------------------------------------------
    // 公共 API
    // ---------------------------------------------------------------------

    /**
     * 设置输出 Surface（主线程）。
     * <ul>
     *   <li>首次非空：保存并（若已 configure）后台构建解码器；</li>
     *   <li>替换为另一个非空 Surface：后台重建解码器以切换输出；</li>
     *   <li>null：解除绑定 Surface（之后若有 codec 会被释放；新帧丢弃，直到再次 setSurface 非空）。</li>
     * </ul>
     * 不抛异常；错误经 onError 报告。release() 后调用无效果。
     */
    public void setSurface(Surface surface) {
        boolean needRebuild;
        synchronized (codecLock) {
            if (released) {
                return;
            }
            Surface old = this.surface;
            if (old == surface) {
                return; // 同一引用重复设置：无操作
            }
            this.surface = surface;
            this.surfaceValid = surface != null;
            if (surface == null) {
                // 释放当前 codec（保留已保存的 csd，便于重新附加 surface 后重建）
                releaseCodecLocked();
                needRebuild = false;
            } else {
                needRebuild = true; // 已有 codec 时也重建以切换输出 surface
            }
        }
        if (needRebuild) {
            scheduleRebuild();
        }
    }

    /**
     * 保存配置并异步（后台线程）构建/重建解码器（网络线程调用，不阻塞）。
     * 对同一会话的重复 configure（发送端旋转/改分辨率）与运行中的新 CONFIG 都走这里：
     * 先释放旧 codec，再按新参数 + 新 csd 新建。
     *
     * @param width  视频宽（像素）
     * @param height 视频高（像素）
     * @param csd0   SPS（Annex-B 或带 4 字节长度前缀均可，自动适配），可为 null/空
     * @param csd1   PPS，可为 null/空
     */
    public void configure(int width, int height, byte[] csd0, byte[] csd1) {
        if (width <= 0 || height <= 0) {
            notifyError("无效的视频尺寸：" + width + "x" + height);
            return;
        }
        synchronized (formatLock) {
            synchronized (codecLock) {
                if (released) {
                    return;
                }
            }
            configured = true;
            cfgWidth = width;
            cfgHeight = height;
            cfgCsd0 = copy(csd0);
            cfgCsd1 = copy(csd1);
            configGeneration.incrementAndGet();
            // 新码流必须以关键帧开始：清掉上一段码流暂存的关键帧，重新等待关键帧
            awaitingKeyframe = true;
            pendingKeyframe = null;
            pendingKeyframePts = 0L;
            // 给紧随其后的首帧（通常是关键帧）留出等待后台构建完成的预算
            feedBudgetMs.set(250L);
        }
        notifySizeChanged(width, height);
        scheduleRebuild();
    }

    /**
     * 送入一帧 H.264 数据（单个 Annex-B access unit，网络线程调用）。
     * 未配置/未绑定 Surface/已 reset/已 release 时直接丢弃。最多阻塞数十毫秒等待输入缓冲；
     * 解码器异常经 onError 报告且不会抛出。
     *
     * @param data     帧数据（Annex-B，可含多个 NAL；不修改该数组）
     * @param keyframe 是否关键帧（仅用于日志；解码器由 bitstream 判断）
     * @param ptsUs    展示时间戳（微秒；<=0 时自动生成递增时间戳）
     */
    public void feed(byte[] data, boolean keyframe, long ptsUs) {
        if (data == null || data.length == 0) {
            return;
        }
        long pts = ptsUs > 0 ? ptsUs : nextSyntheticPts();
        if (keyframe) {
            offerKeyframe(data, pts);
            return;
        }
        MediaCodec c;
        synchronized (codecLock) {
            if (released || awaitingKeyframe) {
                return; // 关键帧送入之前到达的 P 帧：先不送（详见类注释/字段说明）
            }
            c = codec;
            if (c == null) {
                return; // 解码器重建中：等下一个关键帧重新同步
            }
        }
        String feedError = null;
        synchronized (codecLock) {
            if (released || codec != c || awaitingKeyframe) {
                return; // 期间发生 reset/重建：丢弃
            }
            try {
                if (!queueInputLocked(c, data, pts)) {
                    return; // 没有输入缓冲/帧过大：丢弃本帧（避免阻塞网络线程）
                }
            } catch (RuntimeException e) {
                // CodecException / IllegalStateException 等：记录并在释放 codecLock 之后上报
                // （绝不在持锁时调用外部 Listener，防止与 UI 线程互相等待）
                feedError = "送入视频帧失败：" + describe(e);
            }
        }
        if (feedError != null) {
            notifyError(feedError);
        }
    }

    /**
     * 处理关键帧：尽量送入当前解码器；无法立即送入时暂存，由 drain 线程在解码器就绪后补送。
     * 关键帧是解码器重新同步的唯一机会，不能像 P 帧那样随手丢掉。
     */
    private void offerKeyframe(byte[] data, long pts) {
        long deadline = System.currentTimeMillis() + 30L;
        while (true) {
            synchronized (codecLock) {
                if (released) {
                    return;
                }
                if (codec != null && !codecBuildFailed) {
                    break; // 解码器就绪
                }
                if (!configured || !rebuildScheduled.get()) {
                    // 解码器一时半会不会就绪（未配置/构建失败/无 surface）：先暂存；
                    // 若之后 configure 换了码流参数会清掉暂存帧，避免把旧码流送入新解码器。
                    if (configured) {
                        storePendingKeyframeLocked(data, pts);
                    }
                    return;
                }
            }
            long left = deadline - System.currentTimeMillis();
            if (left <= 0L) {
                synchronized (codecLock) {
                    if (!released && configured) {
                        storePendingKeyframeLocked(data, pts);
                    }
                }
                return;
            }
            try {
                Thread.sleep(Math.min(left, 5L));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        String feedError = null;
        boolean fed = false;
        synchronized (codecLock) {
            if (released) {
                return;
            }
            if (codec != null && !codecBuildFailed) {
                try {
                    fed = queueInputLocked(codec, data, pts);
                } catch (RuntimeException e) {
                    feedError = "送入关键帧失败：" + describe(e);
                }
                if (fed) {
                    awaitingKeyframe = false;
                    pendingKeyframe = null; // 更新的关键帧已送入，旧的暂存帧作废
                    pendingKeyframePts = 0L;
                    feedBudgetMs.set(250L);
                } else {
                    storePendingKeyframeLocked(data, pts);
                }
            } else {
                storePendingKeyframeLocked(data, pts);
            }
        }
        if (feedError != null) {
            notifyError(feedError);
        }
    }

    /**
     * 尝试把暂存的关键帧送入当前解码器（drain 线程每轮调用；codec 未就绪时快速返回）。
     */
    private void flushPendingKeyframe() {
        String feedError = null;
        synchronized (codecLock) {
            if (released || pendingKeyframe == null || codec == null || codecBuildFailed) {
                return;
            }
            try {
                if (queueInputLocked(codec, pendingKeyframe, pendingKeyframePts)) {
                    awaitingKeyframe = false;
                    pendingKeyframe = null;
                    pendingKeyframePts = 0L;
                    feedBudgetMs.set(250L);
                }
            } catch (RuntimeException e) {
                // 避免每轮重复失败刷错误；等待下一个关键帧重新同步
                pendingKeyframe = null;
                pendingKeyframePts = 0L;
                feedError = "补送关键帧失败：" + describe(e);
            }
        }
        if (feedError != null) {
            notifyError(feedError);
        }
    }

    /**
     * 尝试把一个 access unit 送入给定解码器（调用方必须持有 codecLock）。
     *
     * @return true 表示已成功 queue；false 表示输入缓冲暂不可用/帧过大（未送入）
     */
    private boolean queueInputLocked(MediaCodec c, byte[] data, long pts) {
        int index = c.dequeueInputBuffer(FEED_WAIT_MS * 1000L);
        if (index < 0) {
            return false;
        }
        ByteBuffer in = c.getInputBuffer(index);
        if (in == null) {
            c.queueInputBuffer(index, 0, 0, pts, 0);
            return false;
        }
        in.clear();
        if (data.length > in.remaining()) {
            // 超过解码器输入缓冲（异常帧）：丢弃，并把输入缓冲还回去
            c.queueInputBuffer(index, 0, 0, pts, 0);
            Log.w(TAG, "frame too large for decoder input buffer: " + data.length);
            return false;
        }
        in.put(data);
        c.queueInputBuffer(index, 0, data.length, pts, 0);
        return true;
    }

    /** 调用方必须持有 codecLock。 */
    private void storePendingKeyframeLocked(byte[] data, long pts) {
        if (data.length > MAX_PENDING_KEYFRAME_BYTES) {
            Log.w(TAG, "keyframe too large to buffer: " + data.length);
            return;
        }
        pendingKeyframe = data.clone();
        pendingKeyframePts = pts;
    }

    /**
     * 重置解码器：释放当前 MediaCodec（保留 surface 与 listener），丢弃后台任务与之后到达的旧数据，
     * 直到下一次 configure。可在网络线程/主线程调用；不会触发 onError。
     */
    public void reset() {
        synchronized (formatLock) {
            synchronized (codecLock) {
                if (released) {
                    return;
                }
                configured = false;
                cfgWidth = 0;
                cfgHeight = 0;
                cfgCsd0 = null;
                cfgCsd1 = null;
                configGeneration.incrementAndGet();
                feedBudgetMs.set(0);
                awaitingKeyframe = true;
                pendingKeyframe = null;
                pendingKeyframePts = 0L;
                releaseCodecLocked();
            }
        }
    }

    /** Closeable 实现：等价于 {@link #release()}（幂等）。 */
    @Override
    public void close() {
        release();
    }

    /**
     * 完全释放（codec、surface 引用、后台线程）；之后所有方法为空操作，不再回调。幂等。
     * 可从任意线程调用（包括 UI 回调线程），不会自锁/自 join。
     */
    public void release() {
        Thread rt;
        Thread dt;
        synchronized (formatLock) {
            synchronized (codecLock) {
                if (released) {
                    return;
                }
                released = true;
                configured = false;
                cfgWidth = 0;
                cfgHeight = 0;
                cfgCsd0 = null;
                cfgCsd1 = null;
                surface = null;
                surfaceValid = false;
                awaitingKeyframe = true;
                pendingKeyframe = null;
                pendingKeyframePts = 0L;
                configGeneration.incrementAndGet();
                releaseCodecLocked();
                rt = rebuildThread;
                dt = drainThread;
                rebuildThread = null;
                drainThread = null;
                rebuildScheduled.set(false);
            }
        }
        Thread self = Thread.currentThread();
        if (rt != null && rt != self) {
            rt.interrupt();
            joinQuietly(rt, 600);
        }
        if (dt != null && dt != self) {
            dt.interrupt();
            joinQuietly(dt, 600);
        }
    }

    // ---------------------------------------------------------------------
    // 后台重建（线程安全）
    // ---------------------------------------------------------------------

    private void scheduleRebuild() {
        if (released) {
            return;
        }
        if (!rebuildScheduled.compareAndSet(false, true)) {
            return; // 已有重建任务：它结束前会重新读取最新配置
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                rebuildLoop();
            }
        }, "PingChuan-VideoRebuild");
        t.setDaemon(true);
        synchronized (codecLock) {
            if (released) {
                rebuildScheduled.set(false);
                return;
            }
            rebuildThread = t;
        }
        try {
            t.start();
        } catch (RuntimeException e) {
            synchronized (codecLock) {
                if (rebuildThread == t) {
                    rebuildThread = null;
                }
                rebuildScheduled.set(false);
            }
            notifyError("无法启动解码器重建线程：" + describe(e));
        }
    }

    private void rebuildLoop() {
        try {
            while (true) {
                long gen;
                int width;
                int height;
                byte[] csd0;
                byte[] csd1;
                Surface target;
                synchronized (formatLock) {
                    synchronized (codecLock) {
                        if (released || !configured) {
                            return;
                        }
                        gen = configGeneration.get();
                        width = cfgWidth;
                        height = cfgHeight;
                        csd0 = cfgCsd0;
                        csd1 = cfgCsd1;
                        target = surface;
                        surfaceValid = target != null;
                        if (target == null) {
                            return; // 无 Surface：释放旧 codec，等 setSurface 再重建
                        }
                    }
                }
                lastAttemptGeneration = gen;
                MediaCodec built;
                try {
                    built = buildCodec(width, height, csd0, csd1, target);
                } catch (RuntimeException e) {
                    synchronized (codecLock) {
                        if (!released && configGeneration.get() == gen) {
                            codecBuildFailed = true;
                            releaseCodecLocked();
                        }
                    }
                    notifyError("视频解码器初始化失败：" + describe(e));
                    if (isSameGeneration(gen)) {
                        return; // 等待下一次 configure（例如更完整的 csd）
                    }
                    continue;
                }
                boolean installed = false;
                synchronized (codecLock) {
                    if (!released && configured && configGeneration.get() == gen
                            && surface == target && target != null) {
                        releaseCodecLocked(); // 释放旧 codec
                        codec = built;
                        codecBuildFailed = false;
                        // 新解码器实例必须从关键帧开始喂；之前暂存的关键帧由 drain 线程补送
                        awaitingKeyframe = true;
                        feedBudgetMs.set(250L);
                        installed = true;
                    }
                }
                if (installed) {
                    ensureDrainRunning();
                    return;
                }
                // 构建期间参数已变化 / surface 被移除 / 已 release：丢弃刚建的 codec，按最新状态重试
                if (built != null) {
                    try {
                        built.stop();
                    } catch (Exception ignore) {
                        // ignore
                    }
                    try {
                        built.release();
                    } catch (Exception ignore) {
                        // ignore
                    }
                }
                if (!isSameGeneration(gen)) {
                    continue; // configure 又来了一次 → 用新参数再建
                }
                synchronized (codecLock) {
                    if (released || !configured || surface == null) {
                        return;
                    }
                }
            }
        } catch (RuntimeException e) {
            notifyError("视频解码器重建异常：" + describe(e));
        } finally {
            boolean needAgain = false;
            synchronized (formatLock) {
                synchronized (codecLock) {
                    if (rebuildThread == Thread.currentThread()) {
                        rebuildThread = null;
                    }
                    rebuildScheduled.set(false);
                    // 关闭竞态窗口：重建线程收尾期间若又有新的 configure/setSurface
                    // （其 CAS 失败而被忽略），这里补一次调度。
                    needAgain = !released && configured && surface != null
                            && lastAttemptGeneration != configGeneration.get();
                }
            }
            if (needAgain) {
                scheduleRebuild();
            }
        }
    }

    private boolean isSameGeneration(long gen) {
        synchronized (codecLock) {
            return !released && configured && configGeneration.get() == gen;
        }
    }

    /**
     * 构建并启动一个 MediaCodec 解码器（不修改 this.codec；由调用方在持有 codecLock 时安装）。
     * 优先同时设置 csd-0/csd-1；若因 csd 不完整失败，且 csd1 为空/无效则仅用 csd-0 重试；
     * 若传入的 csd 看起来是长度前缀格式（非 Annex-B），则转换为 Annex-B 再重试。
     */
    private MediaCodec buildCodec(int width, int height, byte[] csd0, byte[] csd1, Surface target) {
        MediaFormat base = createBaseFormat(width, height);
        String firstError = null;
        boolean[] attempts = {true, false};
        for (int a = 0; a < attempts.length; a++) {
            boolean both = attempts[a];
            byte[][] variants = csdVariant(csd0, csd1, both);
            for (int v = 0; v < variants.length; v++) {
                byte[] c0 = variants[v];
                if (c0 == null || c0.length == 0) {
                    continue;
                }
                MediaFormat fmt = new MediaFormat(base);
                if (both && csd1 != null && csd1.length > 0) {
                    fmt.setByteBuffer("csd-1", ByteBuffer.wrap(csd1));
                }
                fmt.setByteBuffer("csd-0", ByteBuffer.wrap(c0));
                MediaCodec c = null;
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        c = MediaCodec.createDecoderByType(MIME);
                    } else {
                        c = MediaCodec.createDecoderByType(MIME);
                    }
                    c.configure(fmt, target, null, 0);
                    c.start();
                    return c;
                } catch (IOException | RuntimeException e) {
                    if (firstError == null) {
                        firstError = describe(e);
                    }
                    if (c != null) {
                        try {
                            c.stop();
                        } catch (Exception ignore) {
                            // ignore
                        }
                        try {
                            c.release();
                        } catch (Exception ignore) {
                            // ignore
                        }
                    }
                }
            }
            if (!both) {
                break;
            }
        }
        throw new IllegalStateException(firstError == null ? "no usable csd" : firstError);
    }

    private static MediaFormat createBaseFormat(int width, int height) {
        MediaFormat fmt = MediaFormat.createVideoFormat(MIME, width, height);
        try {
            // 许多解码器要求/参考帧率；按发送端 30fps 声明（码流时间戳仍由 ptsUs 决定）
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
        } catch (RuntimeException ignore) {
            // ignore
        }
        return fmt;
    }

    /**
     * 生成 csd-0 候选：原始数据优先；若看起来是 4 字节长度前缀（非 Annex-B）则另给 Annex-B 版本。
     * both=true 时返回 [原csd0, annexB(csd0)]；both=false 时返回 [annexB(csd0) 或 原csd0]（单参数）。
     */
    private static byte[][] csdVariant(byte[] csd0, byte[] csd1, boolean both) {
        if (csd0 == null) {
            return both ? new byte[][]{null, null} : new byte[][]{null};
        }
        boolean startingCode = startsWithStartCode(csd0);
        if (both) {
            if (startingCode) {
                return new byte[][]{csd0};
            }
            byte[] annex = toAnnexB(csd0);
            return annex == null ? new byte[][]{csd0} : new byte[][]{csd0, annex};
        }
        // 仅 csd-0：优先原始数据（部分设备接受长度前缀格式的单个 csd-0），否则 Annex-B 拼接
        byte[] annex = toAnnexB(csd0);
        if (annex == null) {
            return new byte[][]{csd0};
        }
        return new byte[][]{csd0, annex};
    }

    private static boolean startsWithStartCode(byte[] d) {
        return d != null && d.length >= 4 && d[0] == 0 && d[1] == 0
                && ((d[2] == 0 && d[3] == 1) || (d[2] == 1));
    }

    /**
     * 把 csd0（可能是单个或多个 4 字节长度前缀的 NAL，或含 Annex-B 起始码）转为 Annex-B 字节串。
     * 长度前缀解析失败时返回 null。
     */
    private static byte[] toAnnexB(byte[] data) {
        if (data == null || data.length == 0) {
            return null;
        }
        if (containsStartCode(data)) {
            return data; // 已是 Annex-B
        }
        int pos = 0;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(data.length + 16);
        boolean any = false;
        while (pos + 4 <= data.length) {
            int len = (data[pos] & 0xFF) << 24 | (data[pos + 1] & 0xFF) << 16
                    | (data[pos + 2] & 0xFF) << 8 | (data[pos + 3] & 0xFF);
            pos += 4;
            if (len <= 0 || pos + len > data.length) {
                return null; // 不是合法的长度前缀序列
            }
            out.write(0);
            out.write(0);
            out.write(0);
            out.write(1);
            out.write(data, pos, len);
            pos += len;
            any = true;
        }
        if (!any || pos != data.length) {
            return null;
        }
        return out.toByteArray();
    }

    private static boolean containsStartCode(byte[] d) {
        for (int i = 0; i + 2 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && (d[i + 2] == 1 || (d[i + 2] == 0 && i + 3 < d.length && d[i + 3] == 1))) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------------
    // 输出 drain 线程
    // ---------------------------------------------------------------------

    private void ensureDrainRunning() {
        if (released) {
            return;
        }
        Thread t;
        synchronized (codecLock) {
            if (released || drainThread != null) {
                return; // 已有一个存活的 drain 线程（它会一直服务到 release）
            }
            t = new Thread(new Runnable() {
                @Override
                public void run() {
                    drainLoop();
                }
            }, "PingChuan-VideoDrain");
            t.setDaemon(true);
        }
        synchronized (codecLock) {
            if (released || drainThread != null) {
                return;
            }
            drainThread = t;
            drainRunning.set(true);
        }
        try {
            t.start();
        } catch (RuntimeException e) {
            synchronized (codecLock) {
                if (drainThread == t) {
                    drainThread = null;
                }
                drainRunning.set(false);
            }
            notifyError("无法启动解码输出线程：" + describe(e));
        }
    }

    /**
     * 输出 drain 线程：生命周期与解码器对象一致（直到 release），始终为「当前」codec 服务，
     * 因此重建 codec 时无需重启线程，也不会出现「旧线程退出、新 codec 没人 drain」的空窗。
     */
    private void drainLoop() {
        MediaCodec.BufferInfo info = null;
        Thread self = Thread.currentThread();
        try {
            while (!released) {
                // 解码器就绪后补送暂存的关键帧（在送 P 帧之前完成同步）
                flushPendingKeyframe();
                MediaCodec c;
                synchronized (codecLock) {
                    if (released) {
                        break;
                    }
                    c = codec;
                }
                if (c == null) {
                    // 尚未构建 / 重建中 / reset 之后：短暂休眠再检查，不是忙等
                    if (!sleepQuietly(5L)) {
                        break;
                    }
                    continue;
                }
                if (info == null) {
                    info = spareInfos.poll();
                    if (info == null) {
                        info = new MediaCodec.BufferInfo();
                    }
                }
                try {
                    int index = c.dequeueOutputBuffer(info, DRAIN_IDLE_WAIT_MS * 1000L);
                    if (index >= 0) {
                        // 必须尽快释放输出缓冲（configure 时未指定 owner，缓冲归 Surface 所有）
                        c.releaseOutputBuffer(index, true);
                    } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        // 输出格式变化：无需处理，MediaCodec 已自动切换
                    } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        // 暂时没有输出：循环顶部再检查 codec 是否已更换/释放
                    }
                } catch (IllegalStateException ise) {
                    // 旧 codec 已被重建/释放：若已换成新 codec 则直接继续为新 codec 服务；
                    // 若当前仍是这个 codec（异常状态）则短暂休眠，避免忙循环
                    synchronized (codecLock) {
                        if (codec == c) {
                            if (!sleepQuietly(10L)) {
                                break;
                            }
                        }
                    }
                } catch (RuntimeException e) {
                    // 输出异常：报告一次，继续循环（避免线程死亡导致解码停摆）
                    notifyError("读取解码输出失败：" + describe(e));
                    if (!sleepQuietly(20L)) {
                        break;
                    }
                }
            }
        } catch (RuntimeException e) {
            notifyError("解码输出线程异常：" + describe(e));
        } finally {
            spareInfos.offer(info == null ? new MediaCodec.BufferInfo() : info);
            synchronized (codecLock) {
                if (drainThread == self) {
                    drainThread = null;
                }
                drainRunning.set(false);
            }
        }
    }

    /** @return false 表示线程被中断（调用方应退出） */
    private static boolean sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // ---------------------------------------------------------------------
    // 内部工具
    // ---------------------------------------------------------------------

    /** 调用方必须持有 codecLock。 */
    private void releaseCodecLocked() {
        MediaCodec c = codec;
        codec = null;
        if (c != null) {
            try {
                c.stop();
            } catch (Exception ignore) {
                // 可能尚未 start 或已出错
            }
            try {
                c.release();
            } catch (Exception ignore) {
                // ignore
            }
        }
    }

    private long syntheticPts = 0L;

    private long nextSyntheticPts() {
        synchronized (codecLock) {
            syntheticPts += 33333L;
            return syntheticPts;
        }
    }

    private void notifySizeChanged(int width, int height) {
        if (listener == null) {
            return;
        }
        try {
            listener.onVideoSizeChanged(width, height);
        } catch (RuntimeException e) {
            Log.w(TAG, "onVideoSizeChanged callback failed: " + describe(e));
        }
    }

    private void notifyError(String message) {
        if (released) {
            return;
        }
        Log.w(TAG, message);
        if (listener == null) {
            return;
        }
        try {
            listener.onError(message);
        } catch (RuntimeException ignore) {
            // 回调自身异常不能影响解码线程
        }
    }

    private static byte[] copy(byte[] src) {
        return src == null ? null : src.clone();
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

    private static void joinQuietly(Thread t, long ms) {
        try {
            t.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
