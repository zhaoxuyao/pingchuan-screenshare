package com.pingchuan.screenshare.ui;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.pingchuan.screenshare.R;
import com.pingchuan.screenshare.core.Protocol;
import com.pingchuan.screenshare.core.ReceiveServer;
import com.pingchuan.screenshare.core.ReceiverDiscovery;
import com.pingchuan.screenshare.core.VideoDecoder;
import com.pingchuan.screenshare.ui.widget.PulseRingsView;
import com.pingchuan.screenshare.ui.widget.VideoSurfaceView;
import com.pingchuan.screenshare.util.NetUtils;

import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 接收端：全屏沉浸式接收并显示另一台设备的屏幕画面。
 *
 * <p>状态机：WAITING（等待连接 / 审批中）→ CONNECTING（已允许，等待首帧）→ STREAMING（显示画面）。
 * 会话结束（对端结束、断开、本地结束）后回到 WAITING，服务器继续监听。监听失败等致命错误进入 ERROR，
 * 可重试。所有服务器/解码器回调都在后台线程，本 Activity 统一 post 到主线程处理；解码器的
 * {@code configure/feed} 直接在服务器回调线程调用（不阻塞网络线程），{@code setSurface} 只在主线程调用。</p>
 */
public class ReceiveActivity extends Activity implements SurfaceHolder.Callback {

    private static final String TAG = "ReceiveActivity";

    /** 控制栏自动隐藏延时。 */
    private static final long BARS_AUTO_HIDE_MS = 3600L;
    /** 审批倒计时刷新间隔。 */
    private static final long COUNTDOWN_TICK_MS = 250L;
    /** 等待页提示胶囊显示时长。 */
    private static final long NOTICE_SHOW_MS = 6000L;

    private enum UiState { WAITING, CONNECTING, STREAMING, ERROR }

    private final Handler ui = new Handler(Looper.getMainLooper());

    // ---- 视图 ----
    private View root;
    private VideoSurfaceView videoView;
    private View connectingLayer;
    private TextView connectingText;
    private ScrollView waitingScroll;
    private TextView deviceNameView;
    private TextView portView;
    private LinearLayout addrList;
    private TextView noIpView;
    private TextView noticeView;
    private View errorLayer;
    private TextView errorMessageView;
    private View topBar;
    private View bottomBar;
    private TextView topSubView;
    private TextView bottomText;
    private View bottomDot;
    private FrameLayout approvalOverlay;
    private View approvalCard;
    private TextView approvalBodyView;
    private TextView approvalCountdownView;
    private TextView allowButton;
    private TextView rejectButton;
    private PulseRingsView pulseView;

    // ---- 核心对象 ----
    private VideoDecoder decoder;
    /** 当前 Surface（仅主线程访问）。 */
    private Surface videoSurface;
    /** 服务器实例（后台线程会读取用于忙闲判断）。 */
    private volatile ReceiveServer server;
    private ReceiverDiscovery discovery;
    private int discoveryPort = -1;
    /** 服务器代际：每次重启监听 +1，用于丢弃旧服务器/旧会话排队到主线程的回调。 */
    private volatile int serverGen;
    /** 是否有会话（审批中/连接中/投屏中）——用于局域网发现广播的 busy 标记。 */
    private volatile boolean busyFlag;

    // ---- UI 状态 ----
    private volatile UiState state = UiState.WAITING;
    private volatile boolean destroyed;
    private volatile boolean shuttingDown;
    private String senderName = "";
    private int listenPort = Protocol.TCP_PORT;
    private boolean decoderWarning;

    // ---- 审批 ----
    private ReceiveServer.ApprovalRequest pendingApproval;
    private boolean approvalVisible;
    private boolean approvalWasShown;
    private boolean localRejectPending;
    private long approvalDeadline;

    // ======================= 生命周期 =======================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 必须先安装内容视图（DecorView）再进入沉浸式：Android 11+ 在 setContentView 之前
        // 调用 Window.getInsetsController() 会因 mDecor 为空在框架内部直接抛 NPE。
        setContentView(R.layout.activity_receive);
        enterImmersive();

        root = findViewById(R.id.receive_root);
        videoView = findViewById(R.id.receive_video);
        connectingLayer = findViewById(R.id.receive_connecting_layer);
        connectingText = findViewById(R.id.receive_connecting_text);
        waitingScroll = findViewById(R.id.receive_waiting_scroll);
        deviceNameView = findViewById(R.id.receive_device_name);
        portView = findViewById(R.id.receive_port_label);
        addrList = findViewById(R.id.receive_addr_list);
        noIpView = findViewById(R.id.receive_no_ip);
        noticeView = findViewById(R.id.receive_notice);
        errorLayer = findViewById(R.id.receive_error_layer);
        errorMessageView = findViewById(R.id.receive_error_message);
        topBar = findViewById(R.id.receive_top_bar);
        bottomBar = findViewById(R.id.receive_bottom_bar);
        topSubView = findViewById(R.id.receive_top_sub);
        bottomText = findViewById(R.id.receive_bottom_text);
        bottomDot = findViewById(R.id.receive_bottom_dot);
        approvalOverlay = findViewById(R.id.receive_approval_overlay);
        approvalCard = findViewById(R.id.receive_approval_card);
        approvalBodyView = findViewById(R.id.receive_approval_body);
        approvalCountdownView = findViewById(R.id.receive_approval_countdown);
        allowButton = findViewById(R.id.receive_allow);
        rejectButton = findViewById(R.id.receive_reject);
        pulseView = findViewById(R.id.receive_pulse);

        applyInsets(waitingScroll);
        applyInsets(errorLayer);
        applyInsets(approvalOverlay);
        applyInsets(topBar);
        applyInsets(bottomBar);

        // 画面容器：Surface 只在可见时创建；生命周期回调都走主线程
        SurfaceHolder holder = videoView.getHolder();
        holder.addCallback(this);

        decoder = new VideoDecoder(decoderListener);

        deviceNameView.setText(NetUtils.getDeviceName(this));
        portView.setText(getString(R.string.receive_port_label, listenPort));
        rebuildAddressList();

        root.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onRootTap();
            }
        });
        View back = findViewById(R.id.receive_back);
        if (back != null) {
            back.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onBackRequested();
                }
            });
        }
        View stop = findViewById(R.id.receive_stop);
        if (stop != null) {
            stop.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onStopClicked();
                }
            });
        }
        allowButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                allowCurrentApproval();
            }
        });
        rejectButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                rejectCurrentApproval();
            }
        });
        View retry = findViewById(R.id.receive_retry);
        if (retry != null) {
            retry.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    retryServer();
                }
            });
        }
        View home = findViewById(R.id.receive_error_home);
        if (home != null) {
            home.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    shutdownAndFinish();
                }
            });
        }

        state = UiState.WAITING;
        startServer();
    }

    @Override
    protected void onResume() {
        super.onResume();
        enterImmersive();
        if (pulseView != null && waitingScroll.getVisibility() == View.VISIBLE) {
            pulseView.start();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 仅暂停脉冲动画省电；网络会话与解码继续（切后台不中断投屏）
        if (pulseView != null) {
            pulseView.stop();
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        shutdown();
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            enterImmersive();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 横竖屏切换不重建 Activity：重新确认沉浸式与内边距，画面容器会按新的父尺寸重新测量
        enterImmersive();
        if (videoView != null) {
            videoView.requestLayout();
        }
        View[] insetViews = {waitingScroll, errorLayer, approvalOverlay, topBar, bottomBar};
        for (View v : insetViews) {
            if (v != null) {
                v.requestApplyInsets();
            }
        }
    }

    @Override
    public void onBackPressed() {
        onBackRequested();
    }

    // ======================= 沉浸式与 Insets =======================

    private void enterImmersive() {
        Window window = getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            // 显式取 DecorView：即使被更早的生命周期时机调用，也保证 DecorView 已安装，
            // 避免 PhoneWindow.getInsetsController() 内部对 null mDecor 的 NPE。
            View decor = window.getDecorView();
            WindowInsetsController controller = decor.getWindowInsetsController();
            if (controller == null) {
                controller = window.getInsetsController();
            }
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            View decor = window.getDecorView();
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }

    /** 在视图原始 padding 基础上叠加系统栏/刘海安全区，避免等待页与控制栏被遮挡。 */
    private void applyInsets(final View view) {
        if (view == null) {
            return;
        }
        final int baseLeft = view.getPaddingLeft();
        final int baseTop = view.getPaddingTop();
        final int baseRight = view.getPaddingRight();
        final int baseBottom = view.getPaddingBottom();
        view.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int left = insets.getSystemWindowInsetLeft();
                int top = insets.getSystemWindowInsetTop();
                int right = insets.getSystemWindowInsetRight();
                int bottom = insets.getSystemWindowInsetBottom();
                if (Build.VERSION.SDK_INT >= 28) {
                    DisplayCutout cutout = insets.getDisplayCutout();
                    if (cutout != null) {
                        left = Math.max(left, cutout.getSafeInsetLeft());
                        top = Math.max(top, cutout.getSafeInsetTop());
                        right = Math.max(right, cutout.getSafeInsetRight());
                        bottom = Math.max(bottom, cutout.getSafeInsetBottom());
                    }
                }
                v.setPadding(baseLeft + left, baseTop + top, baseRight + right, baseBottom + bottom);
                return insets;
            }
        });
        view.requestApplyInsets();
    }

    // ======================= 等待页面板 =======================

    private void rebuildAddressList() {
        if (addrList == null) {
            return;
        }
        addrList.removeAllViews();
        List<String> ips;
        try {
            ips = NetUtils.getLocalIpv4Addresses();
        } catch (RuntimeException e) {
            ips = null;
        }
        if (ips == null || ips.isEmpty()) {
            noIpView.setVisibility(View.VISIBLE);
            addrList.setVisibility(View.GONE);
            return;
        }
        noIpView.setVisibility(View.GONE);
        addrList.setVisibility(View.VISIBLE);
        int port = listenPort > 0 ? listenPort : Protocol.TCP_PORT;
        for (String ip : ips) {
            if (ip == null || ip.trim().isEmpty()) {
                continue;
            }
            addrList.addView(createAddressRow(ip.trim() + ":" + port));
        }
        if (addrList.getChildCount() == 0) {
            noIpView.setVisibility(View.VISIBLE);
            addrList.setVisibility(View.GONE);
        }
    }

    private TextView createAddressRow(final String address) {
        TextView row = new TextView(this);
        row.setText(address);
        row.setTextColor(getColor(R.color.text_primary));
        row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        row.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        row.setLetterSpacing(0.02f);
        row.setGravity(Gravity.CENTER);
        row.setIncludeFontPadding(false);
        row.setPadding(dp(12), dp(11), dp(12), dp(11));
        row.setBackgroundResource(R.drawable.bg_addr_row);
        row.setClickable(true);
        row.setFocusable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                copyAddress(address);
            }
        });
        return row;
    }

    private void copyAddress(String address) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                return;
            }
            cm.setPrimaryClip(ClipData.newPlainText("pingchuan-address", address));
            if (Build.VERSION.SDK_INT < 33) {
                Toast.makeText(this, getString(R.string.receive_copy_addr_toast, address), Toast.LENGTH_SHORT).show();
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "copyAddress failed", e);
        }
    }

    // ======================= 服务端与会话 =======================

    private void startServer() {
        if (destroyed || shuttingDown) {
            return;
        }
        final int gen = ++serverGen;
        ReceiveServer s = new ReceiveServer(Protocol.TCP_PORT, createServerCallback(gen));
        server = s;
        try {
            s.start();
        } catch (RuntimeException e) {
            Log.e(TAG, "startServer failed", e);
            enterErrorState(getString(R.string.receive_error_default));
        }
    }

    /**
     * 关闭当前服务器/发现/解码器状态（主线程调用）。serverGen 自增使所有旧回调失效。
     * 注意：ReceiveServer.close() 会短暂 join 后台线程（≤约 1.5s），不要在服务器回调线程调用。
     */
    private void disposeNetwork() {
        serverGen++;
        if (discovery != null) {
            try {
                discovery.close();
            } catch (RuntimeException e) {
                Log.w(TAG, "discovery.close failed", e);
            }
            discovery = null;
        }
        discoveryPort = -1;
        if (server != null) {
            try {
                server.close();
            } catch (RuntimeException e) {
                Log.w(TAG, "server.close failed", e);
            }
            server = null;
        }
        detachSurface();
        if (decoder != null) {
            decoder.reset();
        }
    }

    private void ensureDiscovery(int port) {
        if (discovery != null && discoveryPort == port) {
            return;
        }
        if (discovery != null) {
            try {
                discovery.close();
            } catch (RuntimeException e) {
                Log.w(TAG, "discovery.close failed", e);
            }
            discovery = null;
        }
        discoveryPort = port;
        final String name = NetUtils.getDeviceName(this);
        discovery = new ReceiverDiscovery(Protocol.DISCOVERY_PORT, port, name, new BooleanSupplier() {
            @Override
            public boolean getAsBoolean() {
                ReceiveServer s = server;
                return busyFlag || (s != null && s.isStreaming());
            }
        });
        try {
            discovery.start();
        } catch (RuntimeException e) {
            Log.w(TAG, "discovery.start failed", e);
        }
    }

    /**
     * 结束当前会话（本地停止）但继续监听：ReceiveServer 没有“只断开当前会话”的接口，因此关闭并用同一端口重建服务，
     * 局域网发现也随之重建。旧服务器关闭后不再回调，故不会出现重复的断开提示。
     */
    private void stopSessionAndWaitAgain() {
        if (state != UiState.CONNECTING && state != UiState.STREAMING) {
            return;
        }
        disposeNetwork();
        busyFlag = false;
        localRejectPending = false;
        approvalWasShown = false;
        returnToWaiting();
        showWaitingNotice(getString(R.string.receive_stopped_local));
        startServer();
    }

    private void retryServer() {
        if (destroyed || shuttingDown || state != UiState.ERROR) {
            return;
        }
        errorLayer.animate().cancel();
        errorLayer.setAlpha(1f);
        returnToWaiting();
        showWaitingNotice(getString(R.string.receive_waiting_found));
        startServer();
    }

    private void returnToWaiting() {
        state = UiState.WAITING;
        hideBarsForIdle();
        hideApprovalNow();
        videoView.setVisibility(View.GONE);
        videoView.clearVideoSize();
        detachSurface();
        if (decoder != null) {
            decoder.reset();
        }
        connectingLayer.setVisibility(View.GONE);
        connectingLayer.animate().cancel();
        connectingLayer.setAlpha(1f);
        approvalOverlay.animate().cancel();
        approvalOverlay.setVisibility(View.GONE);
        approvalOverlay.setAlpha(1f);
        errorLayer.animate().cancel();
        errorLayer.setVisibility(View.GONE);
        errorLayer.setAlpha(1f);
        waitingScroll.setVisibility(View.VISIBLE);
        waitingScroll.scrollTo(0, 0);
        decoderWarning = false;
        bottomDot.setBackgroundResource(R.drawable.bg_dot_mint);
        bottomText.setText("");
        topBar.animate().cancel();
        bottomBar.animate().cancel();
        topBar.setAlpha(1f);
        bottomBar.setAlpha(1f);
        if (pulseView != null && !destroyed) {
            pulseView.start();
        }
    }

    /** 彻底关闭并退出（不再回调任何 UI）。 */
    private void shutdown() {
        if (shuttingDown) {
            return;
        }
        shuttingDown = true;
        busyFlag = false;
        localRejectPending = false;
        pendingApproval = null;
        approvalVisible = false;
        ui.removeCallbacksAndMessages(null);
        hideBarsForIdle();
        if (noticeView != null) {
            noticeView.animate().cancel();
        }
        if (approvalOverlay != null) {
            approvalOverlay.animate().cancel();
        }
        disposeNetwork();
        if (decoder != null) {
            try {
                decoder.release();
            } catch (RuntimeException e) {
                Log.w(TAG, "decoder.release failed", e);
            }
        }
        if (pulseView != null) {
            pulseView.stop();
        }
    }

    private void shutdownAndFinish() {
        shutdown();
        finish();
    }

    // ======================= 服务器回调（后台线程） =======================

    private ReceiveServer.Callback createServerCallback(final int gen) {
        return new ReceiveServer.Callback() {
            @Override
            public void onListening(final int port) {
                runOnUi(gen, new Runnable() {
                    @Override
                    public void run() {
                        handleListening(port);
                    }
                });
            }

            @Override
            public void onApprovalRequest(final ReceiveServer.ApprovalRequest request) {
                runOnUi(gen, new Runnable() {
                    @Override
                    public void run() {
                        handleApprovalRequest(gen, request);
                    }
                });
            }

            @Override
            public void onStreamStarted(final String name) {
                runOnUi(gen, new Runnable() {
                    @Override
                    public void run() {
                        handleStreamStarted(name);
                    }
                });
            }

            @Override
            public void onConfig(final int width, final int height, final byte[] csd0, final byte[] csd1) {
                // 网络线程：直接配置解码器（configure 不阻塞，内部异步重建 codec）
                if (destroyed || shuttingDown || gen != serverGen || decoder == null) {
                    return;
                }
                decoder.configure(width, height, csd0, csd1);
            }

            @Override
            public void onVideo(final byte[] data, final boolean keyframe, final long ptsUs) {
                // 网络线程：直接喂帧（未配置/无 Surface 时解码器内部安全丢弃）
                if (destroyed || shuttingDown || gen != serverGen || decoder == null) {
                    return;
                }
                decoder.feed(data, keyframe, ptsUs);
            }

            @Override
            public void onDisconnected(final String reason) {
                runOnUi(gen, new Runnable() {
                    @Override
                    public void run() {
                        handleDisconnected(reason);
                    }
                });
            }

            @Override
            public void onError(final String message) {
                runOnUi(gen, new Runnable() {
                    @Override
                    public void run() {
                        handleServerError(message);
                    }
                });
            }
        };
    }

    /** 解码器回调（后台线程）→ 统一 post 主线程。 */
    private final VideoDecoder.Listener decoderListener = new VideoDecoder.Listener() {
        @Override
        public void onVideoSizeChanged(final int width, final int height) {
            runOnUi(new Runnable() {
                @Override
                public void run() {
                    handleVideoSize(width, height);
                }
            });
        }

        @Override
        public void onError(final String message) {
            runOnUi(new Runnable() {
                @Override
                public void run() {
                    handleDecoderError(message);
                }
            });
        }
    };

    private void runOnUi(Runnable action) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed || shuttingDown) {
                    return;
                }
                action.run();
            }
        });
    }

    private void runOnUi(final int gen, final Runnable action) {
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed || shuttingDown || gen != serverGen) {
                    return;
                }
                action.run();
            }
        });
    }

    // ======================= 主线程事件处理 =======================

    private void handleListening(int port) {
        if (state == UiState.ERROR || server == null) {
            return;
        }
        listenPort = port;
        portView.setText(getString(R.string.receive_port_label, port));
        rebuildAddressList();
        ensureDiscovery(port);
    }

    private void handleApprovalRequest(int gen, ReceiveServer.ApprovalRequest request) {
        if (state != UiState.WAITING || approvalVisible) {
            // 非等待态/已有弹窗：按忙拒绝，避免发送端一直等待
            request.reject("接收端忙，请稍后重试");
            return;
        }
        if (gen != serverGen) {
            request.reject("接收端忙，请稍后重试");
            return;
        }
        busyFlag = true;
        showApprovalCard(request);
    }

    private void handleStreamStarted(String name) {
        if (state != UiState.CONNECTING) {
            return;
        }
        if (name != null && !name.trim().isEmpty()) {
            senderName = name.trim();
        }
        connectingText.setText(R.string.receive_buffering);
    }

    private void handleVideoSize(int width, int height) {
        if (state == UiState.CONNECTING) {
            // 收到首个 CONFIG（可能叠加解码器尺寸回调）：切到投屏画面
            videoView.setVideoSize(width, height);
            enterStreamingState();
            return;
        }
        if (state == UiState.STREAMING) {
            // 运行中的再次 CONFIG（发送端旋转/改分辨率）：更新宽高比并恢复底部状态
            videoView.setVideoSize(width, height);
            if (decoderWarning) {
                decoderWarning = false;
                bottomDot.setBackgroundResource(R.drawable.bg_dot_mint);
                bottomText.setText(getString(R.string.receive_streaming, senderName));
            }
        }
    }

    private void handleDecoderError(String message) {
        Log.w(TAG, "decoder error: " + message);
        if (state != UiState.STREAMING) {
            return;
        }
        if (decoderWarning) {
            return;
        }
        decoderWarning = true;
        bottomDot.setBackgroundResource(R.drawable.bg_dot_amber);
        bottomText.setText(R.string.receive_decoder_error);
        showBars(true);
    }

    private void handleDisconnected(String reason) {
        if (state == UiState.ERROR) {
            return;
        }
        String r = reason == null ? "" : reason.trim();
        boolean wasSession = (state == UiState.CONNECTING || state == UiState.STREAMING);
        boolean rejectedLocally = localRejectPending;
        boolean hadApproval = approvalWasShown;
        localRejectPending = false;
        approvalWasShown = false;
        busyFlag = false;
        returnToWaiting();
        if (wasSession) {
            if (r.contains("已结束投屏")) {
                toast(getString(R.string.receive_ended_by_peer));
                showWaitingNotice(getString(R.string.receive_ended_by_peer));
            } else if (!r.isEmpty()) {
                toast(getString(R.string.receive_disconnected_toast, r));
                showWaitingNotice(getString(R.string.receive_disconnected));
            } else {
                toast(getString(R.string.receive_disconnected));
                showWaitingNotice(getString(R.string.receive_disconnected));
            }
        } else {
            // 尚未开始投屏的会话：本地拒绝已提示；审批超时等提示原因；握手失败等只做温和提示
            if (rejectedLocally) {
                // 点击「拒绝」时已 toast(receive_reject_done)
            } else if (hadApproval && !r.isEmpty()) {
                toast(r);
                showWaitingNotice(r);
            } else if (!r.isEmpty()) {
                showWaitingNotice(r);
            }
        }
    }

    private void handleServerError(String message) {
        if (state == UiState.ERROR) {
            return;
        }
        String msg = (message == null || message.trim().isEmpty())
                ? getString(R.string.receive_error_default) : message.trim();
        enterErrorState(msg);
    }

    private void enterErrorState(String message) {
        if (state == UiState.ERROR || shuttingDown || destroyed) {
            return;
        }
        state = UiState.ERROR;
        localRejectPending = false;
        approvalWasShown = false;
        busyFlag = false;
        hideApprovalNow();
        ui.removeCallbacksAndMessages(null);
        disposeNetwork();
        hideBarsForIdle();
        hideNoticeNow();
        videoView.setVisibility(View.GONE);
        videoView.clearVideoSize();
        connectingLayer.setVisibility(View.GONE);
        waitingScroll.setVisibility(View.GONE);
        approvalOverlay.setVisibility(View.GONE);
        approvalOverlay.setAlpha(1f);
        errorMessageView.setText(message);
        errorLayer.setVisibility(View.VISIBLE);
        errorLayer.setAlpha(0f);
        errorLayer.animate().alpha(1f).setDuration(220L).start();
    }

    // ======================= 审批弹窗 =======================

    private void showApprovalCard(ReceiveServer.ApprovalRequest request) {
        pendingApproval = request;
        approvalVisible = true;
        approvalWasShown = true;
        localRejectPending = false;
        hideNoticeNow();
        // 等宽：两按钮等宽 + 间距，保持与 XML 权重布局一致
        approvalBodyView.setText(getString(R.string.receive_approval_body, sanitizeName(request.getSenderName())));
        allowButton.setEnabled(true);
        rejectButton.setEnabled(true);
        allowButton.setAlpha(1f);
        rejectButton.setAlpha(1f);
        approvalOverlay.animate().cancel();
        approvalOverlay.setVisibility(View.VISIBLE);
        approvalOverlay.setAlpha(0f);
        approvalOverlay.animate().alpha(1f).setDuration(180L).start();
        approvalCard.animate().cancel();
        approvalCard.setScaleX(0.94f);
        approvalCard.setScaleY(0.94f);
        approvalCard.setTranslationY(dp(14));
        approvalCard.animate()
                .scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(220L)
                .setInterpolator(new DecelerateInterpolator(1.6f))
                .start();
        approvalDeadline = SystemClock.uptimeMillis() + ReceiveServer.APPROVAL_TIMEOUT_MS;
        ui.removeCallbacks(approvalCountdownRunnable);
        approvalCountdownRunnable.run();
    }

    private final Runnable approvalCountdownRunnable = new Runnable() {
        @Override
        public void run() {
            if (!approvalVisible || pendingApproval == null || destroyed || shuttingDown) {
                return;
            }
            long remain = approvalDeadline - SystemClock.uptimeMillis();
            int seconds = (int) Math.max(0L, (remain + 999L) / 1000L);
            approvalCountdownView.setText(getString(R.string.receive_approval_countdown, seconds));
            if (remain > 0L) {
                ui.postDelayed(this, COUNTDOWN_TICK_MS);
            }
        }
    };

    private void allowCurrentApproval() {
        ReceiveServer.ApprovalRequest req = pendingApproval;
        if (req == null || !approvalVisible) {
            return;
        }
        allowButton.setEnabled(false);
        rejectButton.setEnabled(false);
        allowButton.setAlpha(0.6f);
        rejectButton.setAlpha(0.6f);
        String name = sanitizeName(req.getSenderName());
        int gen = serverGen;
        dismissApproval(true);
        approvalWasShown = false;
        busyFlag = true;
        try {
            req.approve();
        } catch (RuntimeException e) {
            Log.w(TAG, "approve failed", e);
        }
        if (gen == serverGen) {
            enterConnectingState(name);
        }
    }

    private void rejectCurrentApproval() {
        ReceiveServer.ApprovalRequest req = pendingApproval;
        if (req == null || !approvalVisible) {
            return;
        }
        localRejectPending = true;
        approvalWasShown = false;
        dismissApproval(true);
        busyFlag = false;
        try {
            req.reject("");
        } catch (RuntimeException e) {
            Log.w(TAG, "reject failed", e);
        }
        toast(getString(R.string.receive_reject_done));
    }

    private void dismissApproval(boolean animate) {
        ui.removeCallbacks(approvalCountdownRunnable);
        pendingApproval = null;
        boolean wasVisible = approvalVisible;
        approvalVisible = false;
        if (!wasVisible || !animate) {
            approvalOverlay.animate().cancel();
            approvalOverlay.setVisibility(View.GONE);
            approvalOverlay.setAlpha(1f);
            return;
        }
        approvalOverlay.animate().cancel();
        approvalOverlay.animate()
                .alpha(0f)
                .setDuration(150L)
                .withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (!approvalVisible) {
                            approvalOverlay.setVisibility(View.GONE);
                        }
                        approvalOverlay.setAlpha(1f);
                    }
                })
                .start();
    }

    /** 立即隐藏审批层（不带动画，状态切换时使用）。 */
    private void hideApprovalNow() {
        ui.removeCallbacks(approvalCountdownRunnable);
        pendingApproval = null;
        approvalVisible = false;
        if (approvalOverlay != null) {
            approvalOverlay.animate().cancel();
            approvalOverlay.setVisibility(View.GONE);
            approvalOverlay.setAlpha(1f);
        }
    }

    // ======================= 状态切换 =======================

    private void enterConnectingState(String name) {
        state = UiState.CONNECTING;
        senderName = sanitizeName(name);
        busyFlag = true;
        ui.removeCallbacks(hideNoticeRunnable);
        noticeView.animate().cancel();
        noticeView.setVisibility(View.GONE);
        noticeView.setAlpha(1f);
        hideBarsForIdle();
        waitingScroll.setVisibility(View.GONE);
        approvalOverlay.animate().cancel();
        approvalOverlay.setVisibility(View.GONE);
        approvalOverlay.setAlpha(1f);
        errorLayer.setVisibility(View.GONE);
        // 先让 SurfaceView 可见，Surface 创建后解码器即可绑定，尽量不丢首个关键帧
        videoView.setVisibility(View.VISIBLE);
        connectingText.setText(getString(R.string.receive_connected, senderName));
        connectingLayer.setVisibility(View.VISIBLE);
        connectingLayer.setAlpha(0f);
        connectingLayer.animate().alpha(1f).setDuration(180L).start();
    }

    private void enterStreamingState() {
        state = UiState.STREAMING;
        connectingLayer.animate().cancel();
        connectingLayer.setVisibility(View.GONE);
        connectingLayer.setAlpha(1f);
        waitingScroll.setVisibility(View.GONE);
        approvalOverlay.setVisibility(View.GONE);
        approvalOverlay.setAlpha(1f);
        errorLayer.setVisibility(View.GONE);
        decoderWarning = false;
        topSubView.setText(getString(R.string.receive_streaming, senderName));
        bottomDot.setBackgroundResource(R.drawable.bg_dot_mint);
        bottomText.setText(getString(R.string.receive_streaming, senderName));
        showBars(true);
    }

    // ======================= 控制栏（自动隐藏） =======================

    private final Runnable hideBarsRunnable = new Runnable() {
        @Override
        public void run() {
            if (state == UiState.STREAMING) {
                hideBars(true);
            }
        }
    };

    private void showBars(boolean animate) {
        if (state != UiState.STREAMING) {
            return;
        }
        ui.removeCallbacks(hideBarsRunnable);
        topBar.animate().cancel();
        bottomBar.animate().cancel();
        boolean wasHidden = topBar.getVisibility() != View.VISIBLE || topBar.getAlpha() < 0.99f;
        topBar.setVisibility(View.VISIBLE);
        bottomBar.setVisibility(View.VISIBLE);
        if (animate && wasHidden) {
            topBar.setAlpha(0f);
            bottomBar.setAlpha(0f);
            topBar.animate().alpha(1f).setDuration(180L).start();
            bottomBar.animate().alpha(1f).setDuration(180L).start();
        } else {
            topBar.setAlpha(1f);
            bottomBar.setAlpha(1f);
        }
        ui.postDelayed(hideBarsRunnable, BARS_AUTO_HIDE_MS);
    }

    private void hideBars(boolean animate) {
        ui.removeCallbacks(hideBarsRunnable);
        topBar.animate().cancel();
        bottomBar.animate().cancel();
        if (!animate || topBar.getVisibility() != View.VISIBLE) {
            topBar.setVisibility(View.INVISIBLE);
            bottomBar.setVisibility(View.INVISIBLE);
            topBar.setAlpha(1f);
            bottomBar.setAlpha(1f);
            return;
        }
        topBar.animate().alpha(0f).setDuration(160L).withEndAction(new Runnable() {
            @Override
            public void run() {
                if (state == UiState.STREAMING) {
                    topBar.setVisibility(View.INVISIBLE);
                    topBar.setAlpha(1f);
                }
            }
        }).start();
        bottomBar.animate().alpha(0f).setDuration(160L).withEndAction(new Runnable() {
            @Override
            public void run() {
                if (state == UiState.STREAMING) {
                    bottomBar.setVisibility(View.INVISIBLE);
                    bottomBar.setAlpha(1f);
                }
            }
        }).start();
    }

    private void hideBarsForIdle() {
        ui.removeCallbacks(hideBarsRunnable);
        if (topBar == null) {
            return;
        }
        topBar.animate().cancel();
        bottomBar.animate().cancel();
        topBar.setVisibility(View.GONE);
        bottomBar.setVisibility(View.GONE);
        topBar.setAlpha(1f);
        bottomBar.setAlpha(1f);
    }

    private void onRootTap() {
        if (state != UiState.STREAMING) {
            return;
        }
        boolean barsVisible = topBar.getVisibility() == View.VISIBLE && topBar.getAlpha() > 0.5f;
        if (barsVisible) {
            hideBars(true);
        } else {
            showBars(true);
        }
    }

    // ======================= 提示与交互 =======================

    private final Runnable hideNoticeRunnable = new Runnable() {
        @Override
        public void run() {
            if (noticeView.getVisibility() != View.VISIBLE) {
                return;
            }
            noticeView.animate().cancel();
            noticeView.animate().alpha(0f).setDuration(180L).withEndAction(new Runnable() {
                @Override
                public void run() {
                    noticeView.setVisibility(View.GONE);
                    noticeView.setAlpha(1f);
                }
            }).start();
        }
    };

    private void showWaitingNotice(String text) {
        if (text == null || text.trim().isEmpty() || noticeView == null) {
            return;
        }
        if (state != UiState.WAITING) {
            return;
        }
        noticeView.animate().cancel();
        noticeView.setText(text);
        noticeView.setVisibility(View.VISIBLE);
        noticeView.setAlpha(0f);
        noticeView.animate().alpha(1f).setDuration(180L).start();
        ui.removeCallbacks(hideNoticeRunnable);
        ui.postDelayed(hideNoticeRunnable, NOTICE_SHOW_MS);
    }

    private void hideNoticeNow() {
        ui.removeCallbacks(hideNoticeRunnable);
        if (noticeView != null) {
            noticeView.animate().cancel();
            noticeView.setVisibility(View.GONE);
            noticeView.setAlpha(1f);
        }
    }

    private void toast(String text) {
        if (text == null || text.isEmpty() || destroyed) {
            return;
        }
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private void onBackRequested() {
        if (approvalVisible) {
            // 审批弹窗打开时，返回键等同于「拒绝」
            rejectCurrentApproval();
            return;
        }
        if (state == UiState.CONNECTING || state == UiState.STREAMING) {
            UiUtils.showConfirm(this,
                    getString(R.string.receive_leave_confirm_title),
                    getString(R.string.receive_leave_confirm_message),
                    getString(R.string.receive_leave_confirm_ok),
                    true,
                    new Runnable() {
                        @Override
                        public void run() {
                            shutdownAndFinish();
                        }
                    });
            return;
        }
        finish();
    }

    private void onStopClicked() {
        if (approvalVisible) {
            rejectCurrentApproval();
            return;
        }
        if (state != UiState.CONNECTING && state != UiState.STREAMING) {
            return;
        }
        UiUtils.showConfirm(this,
                getString(R.string.receive_stop_confirm_title),
                getString(R.string.receive_stop_confirm_message),
                getString(R.string.receive_stop_confirm_ok),
                true,
                new Runnable() {
                    @Override
                    public void run() {
                        stopSessionAndWaitAgain();
                    }
                });
    }

    // ======================= Surface 回调（主线程） =======================

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (destroyed || shuttingDown) {
            return;
        }
        Surface surface = holder.getSurface();
        if (surface != null && surface.isValid()) {
            videoSurface = surface;
            if (decoder != null) {
                decoder.setSurface(surface);
            }
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (destroyed || shuttingDown) {
            return;
        }
        Surface surface = holder.getSurface();
        if (surface != null && surface.isValid() && surface != videoSurface) {
            videoSurface = surface;
            if (decoder != null) {
                decoder.setSurface(surface);
            }
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        // 返回前必须解除引用：之后 Surface 失效
        if (decoder != null) {
            decoder.setSurface(null);
        }
        videoSurface = null;
    }

    private void detachSurface() {
        if (videoSurface != null && decoder != null) {
            decoder.setSurface(null);
        }
        videoSurface = null;
    }

    // ======================= 小工具 =======================

    private static String sanitizeName(String name) {
        if (name == null) {
            return "未知设备";
        }
        String trimmed = name.trim();
        return trimmed.isEmpty() ? "未知设备" : trimmed;
    }

    private int dp(float value) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        return Math.round(value * dm.density);
    }
}
