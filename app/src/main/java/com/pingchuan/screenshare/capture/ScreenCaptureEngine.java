package com.pingchuan.screenshare.capture;

import android.content.Context;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import com.pingchuan.screenshare.core.Protocol;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 发送端采集/编码/发送引擎。
 *
 * 流程：MediaProjection 虚拟显示 → MediaCodec(H.264) 输入 Surface 硬编 → Protocol 帧 → TCP。
 * 支持发送端旋转时重建编码管线（重新发送 CONFIG）；网络断开/系统停止时回调 onStopped。
 * 所有回调都在后台线程，调用方需自行切回主线程。
 */
public final class ScreenCaptureEngine {

    public interface Listener {
        void onStarted(int width, int height);

        void onStats(long framesSent, long bytesSent, int fps, int width, int height);

        void onError(String message);

        void onStopped(String reason);
    }

    private static final String TAG = "PingChuanCapture";
    private static final int FPS = 30;
    /** 主动请求关键帧的间隔：接收端重建/黑屏后最多约 1 秒即可重新同步。 */
    private static final long SYNC_FRAME_INTERVAL_MS = 1000L;
    private static final int MAX_LONG_SIDE = 1280;
    private static final int MIN_BITRATE = 3_500_000;
    private static final int MAX_BITRATE = 8_000_000;

    private final Context appContext;
    private final MediaProjection projection;
    private final Socket socket;
    private final Listener listener;
    private final OutputStream out;

    private final Object writeLock = new Object();
    private final AtomicBoolean startedRef = new AtomicBoolean(false);
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);
    private final AtomicBoolean userStopped = new AtomicBoolean(false);
    private final AtomicBoolean finished = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean startedNotified = new AtomicBoolean(false);
    private final AtomicLong framesSent = new AtomicLong(0);
    private final AtomicLong bytesSent = new AtomicLong(0);

    private volatile Thread worker;
    private volatile MediaCodec encoder;
    private volatile Surface inputSurface;
    private volatile VirtualDisplay virtualDisplay;
    private volatile MediaProjection.Callback projectionCallback;
    private volatile boolean projectionCallbackRegistered = false;
    private volatile boolean cleaningUp = false;
    private volatile boolean systemStopped = false;

    private volatile int currentWidth = 0;
    private volatile int currentHeight = 0;

    // 以下状态只在 worker 线程访问。
    private boolean configSent = false;
    private long lastStatsAt = 0;
    private long lastStatFrames = 0;
    private long lastStatBytes = 0;
    private int pendingWidth = 0;
    private int pendingHeight = 0;

    public ScreenCaptureEngine(Context context, MediaProjection projection, Socket socket, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.projection = projection;
        this.socket = socket;
        this.listener = listener;
        OutputStream os = null;
        try {
            os = socket == null ? null : socket.getOutputStream();
        } catch (IOException ignored) {
        }
        this.out = os;
    }

    public void start() {
        if (!startedRef.compareAndSet(false, true)) {
            return;
        }
        if (stopRequested.get()) {
            // 启动前已被 stop：直接收尾，不启动线程。
            closeSocketQuietly();
            releaseProjection();
            finished.set(true);
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runWorker();
            }
        }, "pingchuan-capture");
        t.setDaemon(true);
        worker = t;
        t.start();
    }

    /**
     * 主动停止：置停止标志 → 等工作线程发 END 并收尾（最多约 300ms）→ 兜底关闭 socket。
     * 幂等；不 join 无限等待，可从主线程或引擎回调线程调用。
     */
    public void stop() {
        if (userStopped.compareAndSet(false, true)) {
            requestStopInternal(true);
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    public long getFramesSent() {
        return framesSent.get();
    }

    private void requestStopInternal(boolean joinBriefly) {
        stopRequested.set(true);
        running.set(false);
        Thread t = worker;
        if (t != null) {
            try {
                t.interrupt();
            } catch (Throwable ignored) {
            }
        }
        if (joinBriefly && t != null && t != Thread.currentThread()) {
            try {
                // 给工作线程一点时间发送 END 并自行收尾；超时则下面强制关 socket 解除阻塞。
                t.join(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        closeSocketQuietly();
    }

    private void runWorker() {
        boolean failed = false;
        boolean remoteEnded = false;
        String reason = null;
        try {
            if (projection == null) {
                throw new IllegalStateException("录屏权限未授予");
            }
            if (out == null || socket == null || socket.isClosed()) {
                throw new IOException("网络连接已断开");
            }

            projectionCallback = new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    if (finished.get() || cleaningUp) {
                        return;
                    }
                    systemStopped = true;
                    requestStopInternal(false);
                }
            };
            try {
                projection.registerCallback(projectionCallback, new Handler(Looper.getMainLooper()));
                projectionCallbackRegistered = true;
            } catch (Throwable t) {
                throw new IOException("无法注册录屏回调", t);
            }

            running.set(true);
            while (!stopRequested.get()) {
                DisplaySpec spec = readDisplaySpec();
                if (spec == null) {
                    throw new IOException("无法读取屏幕尺寸");
                }
                openPipeline(spec);
                boolean rotate = false;
                long lastRotCheck = 0;
                long lastSyncAt = 0;

                while (!stopRequested.get()) {
                    MediaCodec codec = encoder;
                    if (codec == null) {
                        break;
                    }
                    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                    int index;
                    try {
                        index = codec.dequeueOutputBuffer(info, 10_000);
                    } catch (IllegalStateException ise) {
                        if (stopRequested.get()) {
                            break;
                        }
                        throw new IOException("编码器状态异常", ise);
                    }

                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        handleFormatChanged(codec, spec);
                    } else if (index >= 0) {
                        handleOutputBuffer(codec, index, info, spec);
                    } else if (index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                        // 忽略旧 API 提示。
                    }

                    long now = SystemClock.elapsedRealtime();
                    if (now - lastStatsAt >= 1000) {
                        emitStats(now);
                        lastStatsAt = now;
                    }
                    if (now - lastRotCheck >= 600) {
                        lastRotCheck = now;
                        if (rotationChanged(spec)) {
                            rotate = true;
                            break;
                        }
                    }
                    if (now - lastSyncAt >= SYNC_FRAME_INTERVAL_MS) {
                        lastSyncAt = now;
                        requestSyncFrame(codec);
                    }
                }

                if (stopRequested.get()) {
                    // 由 finally 统一释放（包括虚拟显示）。
                    break;
                }
                if (!rotate) {
                    releasePipeline(false);
                    throw new IOException("编码器意外停止");
                }
                // 旋转：MediaProjection 只创建一次虚拟显示（Android 14+ 不允许重复 create），
                // 这里只拆掉旧编码器并把虚拟显示从旧 Surface 上摘下来，随后按新方向重建编码器、
                // resize 并重新 setSurface。
                releasePipeline(true);
            }
        } catch (RemoteEndedException e) {
            remoteEnded = true;
            reason = "对方已断开连接或网络中断";
        } catch (Throwable t) {
            if (!stopRequested.get()) {
                failed = true;
                reason = friendlyMessage(t);
                Log.w(TAG, "capture failed", t);
            }
        } finally {
            running.set(false);
            releasePipeline(false);
            releaseProjection();
            // 用户主动停止（或系统停止）且对端仍在时，按协议补发 END，再关闭连接。
            if (stopRequested.get() && !failed && !remoteEnded && out != null) {
                try {
                    synchronized (writeLock) {
                        Protocol.writePacket(out, Protocol.TYPE_END, 0, 0L, new byte[0]);
                    }
                } catch (Throwable ignored) {
                }
            }
            closeSocketQuietly();
            finish(failed, remoteEnded, reason);
        }
    }

    /**
     * 主动请求编码器立刻输出一个关键帧。接收端在重建解码器/切换 Surface 后最多约 1 秒即可恢复；
     * 避免低帧率场景下仅依赖编码器按帧数计的关键帧间隔（实测约 14 秒才出一个关键帧）。
     */
    private static void requestSyncFrame(MediaCodec codec) {
        try {
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(params);
        } catch (RuntimeException ignore) {
            // 个别编码器不支持/已释放：忽略，仍会按 KEY_I_FRAME_INTERVAL 定期出关键帧
        }
    }

    private void openPipeline(DisplaySpec spec) throws IOException {
        int outW = spec.outW;
        int outH = spec.outH;
        MediaCodec codec = null;
        Surface surface = null;
        VirtualDisplay vd = null;
        try {
            MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_BIT_RATE, computeBitrate(outW, outH));
            format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            format.setInteger(MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Throwable first) {
                // 少数编码器不接受显式码率模式，退回默认配置再试一次。
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                MediaFormat fallback = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH);
                fallback.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                fallback.setInteger(MediaFormat.KEY_BIT_RATE, computeBitrate(outW, outH));
                fallback.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
                fallback.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
                codec.configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }

            surface = codec.createInputSurface();
            codec.start();

            VirtualDisplay existing = virtualDisplay;
            if (existing == null) {
                // 整个共享会话只在这里创建一次虚拟显示。
                vd = projection.createVirtualDisplay(
                        "PingChuanCapture",
                        outW, outH, spec.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        surface, null, null);
                if (vd == null) {
                    throw new IOException("无法创建屏幕镜像");
                }
                virtualDisplay = vd;
            } else {
                // 旋转后复用同一个虚拟显示：先改尺寸，再绑定新编码器的输入 Surface。
                try {
                    existing.resize(outW, outH, spec.densityDpi);
                    existing.setSurface(surface);
                } catch (Throwable t) {
                    throw new IOException("屏幕旋转后重建镜像失败", t);
                }
            }

            encoder = codec;
            inputSurface = surface;
            currentWidth = outW;
            currentHeight = outH;
            pendingWidth = outW;
            pendingHeight = outH;
            configSent = false;

            long now = SystemClock.elapsedRealtime();
            lastStatsAt = now;
            lastStatFrames = framesSent.get();
            lastStatBytes = bytesSent.get();

            if (startedNotified.compareAndSet(false, true)) {
                try {
                    listener.onStarted(outW, outH);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            // 清理半初始化资源（局部变量尚未赋给成员）。
            if (vd != null) {
                try {
                    vd.release();
                } catch (Throwable ignored) {
                }
            }
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
            }
            if (surface != null) {
                try {
                    surface.release();
                } catch (Throwable ignored) {
                }
            }
            if (t instanceof IOException) {
                throw (IOException) t;
            }
            throw new IOException("启动屏幕编码失败：" + safeMessage(t), t);
        }
    }

    private void handleFormatChanged(MediaCodec codec, DisplaySpec spec) throws IOException {
        MediaFormat format;
        try {
            format = codec.getOutputFormat();
        } catch (Throwable t) {
            return;
        }
        if (format == null) {
            return;
        }
        byte[] csd0 = toBytes(format.getByteBuffer("csd-0"));
        byte[] csd1 = toBytes(format.getByteBuffer("csd-1"));
        if (csd0 != null && csd0.length > 0 && !configSent) {
            sendConfig(spec.outW, spec.outH, csd0, csd1);
        }
    }

    private void handleOutputBuffer(MediaCodec codec, int index, MediaCodec.BufferInfo info,
                                    DisplaySpec spec) throws IOException {
        byte[] data = null;
        try {
            if (info.size > 0) {
                ByteBuffer buf = codec.getOutputBuffer(index);
                if (buf != null) {
                    int offset = info.offset;
                    int size = info.size;
                    buf.position(offset);
                    buf.limit(offset + size);
                    data = new byte[size];
                    buf.get(data);
                }
            }
        } catch (Throwable t) {
            // 读取失败时释放并结束本轮；避免泄漏输出缓冲。
            try {
                codec.releaseOutputBuffer(index, false);
            } catch (Throwable ignored) {
            }
            throw new IOException("读取编码数据失败", t);
        }
        try {
            codec.releaseOutputBuffer(index, false);
        } catch (Throwable ignored) {
        }
        if (data == null || data.length == 0) {
            return;
        }

        boolean configBuffer = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
        boolean keyFrame = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 || configBuffer;

        if (configBuffer) {
            if (!configSent) {
                sendConfig(spec.outW, spec.outH, data, null);
            }
            return;
        }

        if (!configSent) {
            // 极端情况下编码器没有通过 format changed 给出 CSD，从关键帧里提取 SPS/PPS。
            if (keyFrame) {
                byte[][] csd = extractCsd(data);
                if (csd != null) {
                    sendConfig(spec.outW, spec.outH, csd[0], csd[1]);
                }
            }
            if (!configSent) {
                // 配置尚未就绪：丢弃，等待下一个关键帧（I 帧间隔 1 秒，不会长期黑屏）。
                return;
            }
        }

        int flags = keyFrame ? Protocol.FLAG_KEYFRAME : 0;
        writeVideo(flags, info.presentationTimeUs, data);
        framesSent.incrementAndGet();
        bytesSent.addAndGet(data.length);
    }

    private void sendConfig(int width, int height, byte[] csd0, byte[] csd1) throws IOException {
        byte[] payload = Protocol.packConfig(width, height, csd0, csd1);
        try {
            synchronized (writeLock) {
                Protocol.writePacket(out, Protocol.TYPE_CONFIG, 1, 0L, payload);
            }
        } catch (IOException e) {
            throw new RemoteEndedException(e);
        }
        configSent = true;
    }

    private void writeVideo(int flags, long ptsUs, byte[] data) throws IOException {
        try {
            synchronized (writeLock) {
                Protocol.writePacket(out, Protocol.TYPE_VIDEO, flags, ptsUs, data);
            }
        } catch (IOException e) {
            throw new RemoteEndedException(e);
        }
    }

    private void emitStats(long now) {
        long totalFrames = framesSent.get();
        long totalBytes = bytesSent.get();
        long dt = Math.max(1, now - lastStatsAt);
        int fps = (int) Math.max(0, Math.min(999, (totalFrames - lastStatFrames) * 1000L / dt));
        lastStatFrames = totalFrames;
        lastStatBytes = totalBytes;
        try {
            listener.onStats(totalFrames, totalBytes, fps, currentWidth, currentHeight);
        } catch (Throwable ignored) {
        }
    }

    private boolean rotationChanged(DisplaySpec spec) {
        DisplaySpec now = readDisplaySpec();
        if (now == null) return false;
        return now.rotation != spec.rotation || now.outW != spec.outW || now.outH != spec.outH;
    }

    /**
     * @param keepVirtualDisplay true 仅用于发送端旋转：保留虚拟显示，只把它从旧 Surface 上摘下来；
     *                           false 用于会话结束/出错，连同虚拟显示一起释放。
     */
    private void releasePipeline(boolean keepVirtualDisplay) {
        VirtualDisplay vd = virtualDisplay;
        if (vd != null) {
            if (keepVirtualDisplay) {
                try {
                    vd.setSurface(null);
                } catch (Throwable ignored) {
                }
            } else {
                virtualDisplay = null;
                try {
                    vd.release();
                } catch (Throwable ignored) {
                }
            }
        }
        MediaCodec codec = encoder;
        encoder = null;
        if (codec != null) {
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
        }
        Surface surface = inputSurface;
        inputSurface = null;
        if (surface != null) {
            try {
                surface.release();
            } catch (Throwable ignored) {
            }
        }
        configSent = false;
    }

    private void releaseProjection() {
        cleaningUp = true;
        MediaProjection.Callback cb = projectionCallback;
        if (cb != null && projectionCallbackRegistered && projection != null) {
            projectionCallbackRegistered = false;
            try {
                projection.unregisterCallback(cb);
            } catch (Throwable ignored) {
            }
        }
        if (projection != null) {
            try {
                projection.stop();
            } catch (Throwable ignored) {
            }
        }
    }

    private void closeSocketQuietly() {
        try {
            if (socket != null && !socket.isClosed()) {
                socket.close();
            }
        } catch (Throwable ignored) {
        }
    }

    private void finish(boolean failed, boolean remoteEnded, String reason) {
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        if (userStopped.get()) {
            // 用户主动 stop()：不再回调。
            return;
        }
        String msg = reason != null ? reason : (systemStopped ? "屏幕共享已停止" : "共享已结束");
        try {
            if (failed) {
                listener.onError(msg);
            } else {
                listener.onStopped(msg);
            }
        } catch (Throwable ignored) {
        }
    }

    private static String friendlyMessage(Throwable t) {
        String m = safeMessage(t);
        if (m == null || m.isEmpty()) {
            return "屏幕共享启动失败";
        }
        if (m.contains("屏幕旋转后重建镜像失败")) {
            return "屏幕旋转后画面恢复失败，请重新发起共享";
        }
        if (m.contains("multiple") || m.contains("createVirtualDisplay")) {
            return "系统限制了重复创建屏幕镜像，请重新发起共享";
        }
        if (m.contains("foreground service") || m.contains("FOREGROUND_SERVICE")
                || m.contains("MEDIA_PROJECTION")) {
            return "录屏前台服务未就绪，请重新发起共享并允许录屏";
        }
        if (m.contains("Permission") || m.contains("permission") || m.contains("SecurityException")) {
            return "没有录屏权限，请重新发起共享并允许录屏";
        }
        if (m.contains("Codec") || m.contains("codec") || m.contains("MediaCodec")) {
            return "当前设备不支持屏幕编码（H.264）或编码器初始化失败";
        }
        return "共享失败：" + m;
    }

    private static String safeMessage(Throwable t) {
        if (t == null) return "";
        String m = t.getMessage();
        if (m == null) m = t.getClass().getSimpleName();
        return m;
    }

    private static int computeBitrate(int w, int h) {
        long raw = (long) w * (long) h * FPS * 18L / 100L;
        if (raw < MIN_BITRATE) raw = MIN_BITRATE;
        if (raw > MAX_BITRATE) raw = MAX_BITRATE;
        return (int) raw;
    }

    private static final class DisplaySpec {
        int rotation;
        int outW;
        int outH;
        int densityDpi;
    }

    private DisplaySpec readDisplaySpec() {
        try {
            DisplayManager dm = (DisplayManager) appContext.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) return null;
            Display display = dm.getDisplay(Display.DEFAULT_DISPLAY);
            if (display == null) return null;
            Point size = new Point();
            display.getRealSize(size);
            if (size.x <= 0 || size.y <= 0) return null;
            int rotation = display.getRotation();
            int longSide = Math.max(size.x, size.y);
            int outW;
            int outH;
            if (longSide <= MAX_LONG_SIDE) {
                outW = size.x;
                outH = size.y;
            } else {
                float scale = (float) MAX_LONG_SIDE / (float) longSide;
                outW = Math.max(2, Math.round(size.x * scale));
                outH = Math.max(2, Math.round(size.y * scale));
            }
            outW &= ~1;
            outH &= ~1;
            if (outW < 2) outW = 2;
            if (outH < 2) outH = 2;
            DisplaySpec spec = new DisplaySpec();
            spec.rotation = rotation;
            spec.outW = outW;
            spec.outH = outH;
            spec.densityDpi = appContext.getResources().getDisplayMetrics().densityDpi;
            if (spec.densityDpi <= 0) spec.densityDpi = 320;
            return spec;
        } catch (Throwable t) {
            Log.w(TAG, "readDisplaySpec failed", t);
            return null;
        }
    }

    private static byte[] toBytes(ByteBuffer buffer) {
        if (buffer == null) return null;
        try {
            ByteBuffer dup = buffer.duplicate();
            dup.position(0);
            int n = dup.remaining();
            if (n <= 0) return null;
            byte[] out = new byte[n];
            dup.get(out);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 从 Annex-B 码流里提取 SPS(7)/PPS(8)，组装成 csd0/csd1。找不到返回 null。
     */
    private static byte[][] extractCsd(byte[] data) {
        if (data == null || data.length < 8) return null;
        byte[] sps = null;
        byte[] pps = null;
        int i = 0;
        int n = data.length;
        while (i + 3 < n) {
            int start = -1;
            int nalStart = -1;
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                start = i;
                nalStart = i + 3;
            } else if (i + 4 < n && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
                start = i;
                nalStart = i + 4;
            }
            if (start < 0 || nalStart >= n) {
                i++;
                continue;
            }
            int next = n;
            for (int j = nalStart + 1; j + 2 < n; j++) {
                if (data[j] == 0 && data[j + 1] == 0 && (data[j + 2] == 1
                        || (j + 3 < n && data[j + 2] == 0 && data[j + 3] == 1))) {
                    next = j;
                    break;
                }
            }
            int type = data[nalStart] & 0x1f;
            if (type == 7 || type == 8) {
                // 统一用 4 字节起始码。
                int payloadLen = next - nalStart;
                byte[] unit = new byte[4 + payloadLen];
                unit[0] = 0;
                unit[1] = 0;
                unit[2] = 0;
                unit[3] = 1;
                System.arraycopy(data, nalStart, unit, 4, payloadLen);
                if (type == 7 && sps == null) {
                    sps = unit;
                } else if (type == 8 && pps == null) {
                    pps = unit;
                }
            }
            i = next;
        }
        if (sps == null) return null;
        return new byte[][]{sps, pps};
    }

    private static final class RemoteEndedException extends IOException {
        RemoteEndedException(Throwable cause) {
            super("remote ended", cause);
        }
    }
}
