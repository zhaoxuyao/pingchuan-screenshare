package com.pingchuan.screenshare.ui;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.pingchuan.screenshare.R;
import com.pingchuan.screenshare.capture.ScreenCaptureEngine;
import com.pingchuan.screenshare.core.DiscoveredDevice;
import com.pingchuan.screenshare.core.Protocol;
import com.pingchuan.screenshare.core.SenderClient;
import com.pingchuan.screenshare.core.SenderDiscovery;
import com.pingchuan.screenshare.service.ProjectionGuardService;
import com.pingchuan.screenshare.ui.widget.PulseRingsView;
import com.pingchuan.screenshare.util.NetUtils;

import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 发送端：发现设备 → 连接握手（等待对方允许）→ 录屏授权 → 启动前台保护服务 → 开始投屏 → 共享面板。
 * 状态机：IDLE → CONNECTING → WAITING → PERMISSION → STARTING → SHARING，任何异常路径回到 IDLE 并展示原因。
 */
public class SendActivity extends Activity {

    private static final int REQ_CAPTURE = 1001;
    private static final int REQ_NOTIF = 1002;
    private static final int SCAN_DURATION_MS = 4500;
    private static final long WAITING_UI_DELAY_MS = 800L;
    private static final long GUARD_AWAIT_MS = 1500L;

    private enum UiState {
        IDLE, CONNECTING, WAITING, PERMISSION, STARTING, SHARING
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService executor;

    // ---- state machine ----
    private UiState state = UiState.IDLE;
    private UiState lastRenderedState = null;
    private int scanGen = 0;
    private int connectGen = 0;
    private int sessionId = 0;
    private boolean scanning = false;
    private boolean receiverRegistered = false;
    private boolean notifRequested = false;

    // ---- connection / capture ----
    private Socket socket;
    private String targetName = "";
    private String targetHost = "";
    private int targetPort = Protocol.TCP_PORT;
    private MediaProjection mediaProjection;
    private ScreenCaptureEngine engine;

    // ---- scan result ----
    private final List<DiscoveredDevice> devices = new ArrayList<DiscoveredDevice>();

    // ---- share stats ----
    private long shareStartElapsed = 0L;
    private long lastStatsAt = 0L;
    private long lastStatsBytes = 0L;
    private String lastTimerText = "";

    // ---- views ----
    private ScrollView sendScroll;
    private View errorBanner;
    private TextView errorText;
    private View sectionDevices;
    private View sectionConnecting;
    private View sectionSharing;
    private View scanRings;
    private View emptyRings;
    private View connectingRings;
    private TextView scanStatus;
    private View refreshBtn;
    private View emptyView;
    private TextView emptyTitle;
    private TextView emptySub;
    private LinearLayout deviceList;
    private EditText ipInput;
    private View connectBtn;
    private TextView manualError;
    private TextView connectingTitle;
    private TextView connectingSub;
    private View cancelBtn;
    private TextView timerView;
    private TextView targetView;
    private TextView fpsView;
    private TextView bitrateView;
    private TextView framesView;
    private TextView resolutionView;
    private View stopBtn;

    private final BroadcastReceiver stopReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && ProjectionGuardService.ACTION_STOP_SHARE.equals(intent.getAction())) {
                // 通知栏「停止共享」：停止并回到设备列表
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (state == UiState.SHARING) {
                            stopSharing(false);
                            toast(getString(R.string.send_stopped));
                        }
                    }
                });
            }
        }
    };

    private final Runnable timerTick = new Runnable() {
        @Override
        public void run() {
            if (state != UiState.SHARING) {
                return;
            }
            long elapsed = SystemClock.elapsedRealtime() - shareStartElapsed;
            if (elapsed < 0L) {
                elapsed = 0L;
            }
            long totalSec = elapsed / 1000L;
            String text;
            if (totalSec >= 3600L) {
                text = String.format(Locale.US, "%d:%02d:%02d", totalSec / 3600L, (totalSec % 3600L) / 60L, totalSec % 60L);
            } else {
                text = String.format(Locale.US, "%02d:%02d", totalSec / 60L, totalSec % 60L);
            }
            if (!text.equals(lastTimerText)) {
                lastTimerText = text;
                if (timerView != null) {
                    timerView.setText(text);
                }
            }
            mainHandler.postDelayed(this, 250L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_send);

        mainHandler.removeCallbacksAndMessages(null);
        executor = Executors.newCachedThreadPool();

        Window window = getWindow();
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(getColor(R.color.bg_deep));

        bindViews();
        applyInsets();
        bindActions();
        registerStopReceiver();
        maybeRequestNotificationPermission();

        updateUi();
        updateScanStatus();
        startScan();
    }

    private void bindViews() {
        sendScroll = (ScrollView) findViewById(R.id.send_scroll);
        errorBanner = findViewById(R.id.send_error_banner);
        errorText = (TextView) findViewById(R.id.send_error_text);
        sectionDevices = findViewById(R.id.section_devices);
        sectionConnecting = findViewById(R.id.section_connecting);
        sectionSharing = findViewById(R.id.section_sharing);
        scanRings = findViewById(R.id.send_scan_rings);
        emptyRings = findViewById(R.id.send_empty_rings);
        connectingRings = findViewById(R.id.send_connecting_rings);
        scanStatus = (TextView) findViewById(R.id.send_scan_status);
        refreshBtn = findViewById(R.id.send_refresh_btn);
        emptyView = findViewById(R.id.send_empty);
        emptyTitle = (TextView) findViewById(R.id.send_empty_title);
        emptySub = (TextView) findViewById(R.id.send_empty_sub);
        deviceList = (LinearLayout) findViewById(R.id.send_device_list);
        ipInput = (EditText) findViewById(R.id.send_ip_input);
        connectBtn = findViewById(R.id.send_connect_btn);
        manualError = (TextView) findViewById(R.id.send_manual_error);
        connectingTitle = (TextView) findViewById(R.id.send_connecting_title);
        connectingSub = (TextView) findViewById(R.id.send_connecting_sub);
        cancelBtn = findViewById(R.id.send_cancel_btn);
        timerView = (TextView) findViewById(R.id.send_timer);
        targetView = (TextView) findViewById(R.id.send_target);
        fpsView = (TextView) findViewById(R.id.send_fps);
        bitrateView = (TextView) findViewById(R.id.send_bitrate);
        framesView = (TextView) findViewById(R.id.send_frames);
        resolutionView = (TextView) findViewById(R.id.send_resolution);
        stopBtn = findViewById(R.id.send_stop_btn);
    }

    private void applyInsets() {
        if (sendScroll == null) {
            return;
        }
        final int baseL = sendScroll.getPaddingLeft();
        final int baseT = sendScroll.getPaddingTop();
        final int baseR = sendScroll.getPaddingRight();
        final int baseB = sendScroll.getPaddingBottom();
        sendScroll.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets insets) {
                v.setPadding(
                        baseL + insets.getSystemWindowInsetLeft(),
                        baseT + insets.getSystemWindowInsetTop(),
                        baseR + insets.getSystemWindowInsetRight(),
                        baseB + insets.getSystemWindowInsetBottom());
                return insets;
            }
        });
        sendScroll.requestApplyInsets();
    }

    private void bindActions() {
        View back = findViewById(R.id.send_back);
        if (back != null) {
            back.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onBackPressed();
                }
            });
        }

        View errorClose = findViewById(R.id.send_error_close);
        if (errorClose != null) {
            errorClose.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    hideError();
                }
            });
        }

        refreshBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (scanning || state != UiState.IDLE) {
                    return;
                }
                hideError();
                startScan();
            }
        });

        connectBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onManualConnect();
            }
        });

        ipInput.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_GO
                        || actionId == EditorInfo.IME_ACTION_SEND) {
                    onManualConnect();
                    return true;
                }
                return false;
            }
        });

        cancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cancelAttempt();
            }
        });

        stopBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (state != UiState.SHARING) {
                    return;
                }
                UiUtils.showConfirm(SendActivity.this,
                        getString(R.string.send_stop_confirm_title),
                        getString(R.string.send_stop_confirm_message),
                        getString(R.string.send_stop_confirm_ok),
                        true,
                        new Runnable() {
                            @Override
                            public void run() {
                                stopSharing(true);
                            }
                        });
            }
        });
    }

    private void registerStopReceiver() {
        if (receiverRegistered) {
            return;
        }
        try {
            IntentFilter filter = new IntentFilter(ProjectionGuardService.ACTION_STOP_SHARE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(stopReceiver, filter);
            }
            receiverRegistered = true;
        } catch (Throwable ignored) {
            receiverRegistered = false;
        }
    }

    private void unregisterStopReceiver() {
        if (!receiverRegistered) {
            return;
        }
        try {
            unregisterReceiver(stopReceiver);
        } catch (Throwable ignored) {
            // ignore
        }
        receiverRegistered = false;
    }

    private void maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || notifRequested) {
            return;
        }
        try {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifRequested = true;
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            } else {
                notifRequested = true;
            }
        } catch (Throwable ignored) {
            // 通知权限仅影响前台服务通知的展示，失败不影响投屏
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        // 通知权限结果不影响共享流程，忽略。
    }

    // =====================================================================
    // 设备发现
    // =====================================================================

    private void startScan() {
        if (state != UiState.IDLE || scanning) {
            return;
        }
        final int gen = ++scanGen;
        scanning = true;
        setScanningUi(true);
        scanStatus.setText(R.string.send_scanning);

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                List<DiscoveredDevice> found = null;
                try {
                    found = new SenderDiscovery(Protocol.DISCOVERY_PORT, Protocol.TCP_PORT).scan(SCAN_DURATION_MS);
                } catch (Throwable ignored) {
                    found = null;
                }
                final List<DiscoveredDevice> result = found == null ? new ArrayList<DiscoveredDevice>() : new ArrayList<DiscoveredDevice>(found);
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (gen != scanGen || state != UiState.IDLE) {
                            return;
                        }
                        scanning = false;
                        renderDevices(result);
                        setScanningUi(false);
                        updateScanStatus();
                    }
                });
            }
        }, "pc-scan");
        t.setDaemon(true);
        t.start();
    }

    private void setScanningUi(boolean isScanning) {
        if (scanRings != null) {
            scanRings.setVisibility(isScanning ? View.VISIBLE : View.GONE);
        }
        if (refreshBtn != null) {
            refreshBtn.setEnabled(!isScanning);
            refreshBtn.setAlpha(isScanning ? 0.5f : 1f);
        }
    }

    private void updateScanStatus() {
        if (scanStatus == null) {
            return;
        }
        if (scanning) {
            scanStatus.setText(R.string.send_scanning);
            return;
        }
        int n = devices.size();
        if (n <= 0) {
            scanStatus.setText(R.string.send_scan_none);
        } else {
            scanStatus.setText(getString(R.string.send_scan_found, n));
        }
    }

    private void renderDevices(List<DiscoveredDevice> list) {
        devices.clear();
        if (list != null) {
            devices.addAll(list);
        }
        deviceList.removeAllViews();
        android.view.LayoutInflater inflater = android.view.LayoutInflater.from(this);
        int gap = UiUtils.dp(this, 10);
        for (int i = 0; i < devices.size(); i++) {
            final DiscoveredDevice d = devices.get(i);
            View item = inflater.inflate(R.layout.item_device, deviceList, false);
            TextView name = (TextView) item.findViewById(R.id.device_name);
            TextView ip = (TextView) item.findViewById(R.id.device_ip);
            TextView status = (TextView) item.findViewById(R.id.device_status);
            name.setText(d.name);
            ip.setText(d.host + ":" + d.port);
            if (d.busy) {
                status.setText(R.string.send_status_busy);
                status.setBackgroundResource(R.drawable.bg_pill_busy);
                status.setTextColor(getColor(R.color.amber));
                item.setAlpha(0.72f);
            } else {
                status.setText(R.string.send_status_idle);
                status.setBackgroundResource(R.drawable.bg_pill_mint);
                status.setTextColor(getColor(R.color.mint));
                item.setAlpha(1f);
            }
            ViewGroup.LayoutParams lp = item.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                ((LinearLayout.LayoutParams) lp).bottomMargin = (i == devices.size() - 1) ? 0 : gap;
            }
            item.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (state != UiState.IDLE) {
                        return;
                    }
                    if (d.busy) {
                        toast(getString(R.string.send_device_busy_toast, d.name));
                        return;
                    }
                    beginConnect(d.name, d.host, d.port);
                }
            });
            deviceList.addView(item);
        }
        boolean empty = devices.isEmpty();
        emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
        deviceList.setVisibility(empty ? View.GONE : View.VISIBLE);
        if (empty) {
            emptyTitle.setText(R.string.send_scan_empty);
            emptySub.setText(R.string.send_scan_empty_sub);
        }
    }

    // =====================================================================
    // 连接
    // =====================================================================

    private void onManualConnect() {
        if (state != UiState.IDLE) {
            return;
        }
        String raw = ipInput.getText() == null ? "" : ipInput.getText().toString().trim();
        if (raw.isEmpty()) {
            showManualError(getString(R.string.send_manual_invalid));
            return;
        }
        String host;
        int port;
        try {
            host = NetUtils.normalizeHost(raw);
            port = NetUtils.parsePort(raw, Protocol.TCP_PORT);
        } catch (Throwable t) {
            showManualError(getString(R.string.send_manual_invalid));
            return;
        }
        if (host == null || host.trim().isEmpty() || !NetUtils.isValidHost(host) || port < 1 || port > 65535) {
            showManualError(getString(R.string.send_manual_invalid));
            return;
        }
        hideManualError();
        hideKeyboard();
        beginConnect(host, host, port);
    }

    private void showManualError(String message) {
        if (manualError == null) {
            return;
        }
        manualError.setText(message);
        manualError.setVisibility(View.VISIBLE);
    }

    private void hideManualError() {
        if (manualError != null) {
            manualError.setVisibility(View.GONE);
        }
    }

    private void beginConnect(String name, String host, int port) {
        if (state != UiState.IDLE) {
            return;
        }
        hideError();
        hideManualError();
        hideKeyboard();
        // 让仍在进行的扫描结果失效。
        scanGen++;
        scanning = false;
        setScanningUi(false);

        final int gen = ++connectGen;
        targetName = name == null || name.trim().isEmpty() ? host : name.trim();
        targetHost = host;
        targetPort = port;

        state = UiState.CONNECTING;
        updateConnectingUi(R.string.send_connecting_title, getString(R.string.send_connecting_sub, targetName));
        updateUi();

        // 800ms 后仍未拿到握手结果 → 展示「等待对方允许」；改由对端设备名文案。
        mainHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (gen != connectGen || state != UiState.CONNECTING) {
                    return;
                }
                state = UiState.WAITING;
                updateConnectingUi(R.string.send_waiting_title, getString(R.string.send_waiting_sub, targetName));
                updateUi();
            }
        }, WAITING_UI_DELAY_MS);

        final String deviceName = NetUtils.getDeviceName(this);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                final SenderClient.Result r;
                try {
                    r = SenderClient.connect(host, port, deviceName, 8000, 12000);
                } catch (Throwable e) {
                    final String m = e.getMessage() == null ? "" : e.getMessage();
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (gen != connectGen || state == UiState.IDLE) {
                                return;
                            }
                            String reason = m.isEmpty() ? "连接失败，请稍后重试" : "连接失败：" + m;
                            connectFailed(gen, reason);
                        }
                    });
                    return;
                }
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) {
                            if (r != null && r.socket != null) {
                                SenderClient.closeQuietly(r.socket);
                            }
                            return;
                        }
                        if (gen != connectGen) {
                            if (r != null && r.socket != null) {
                                SenderClient.closeQuietly(r.socket);
                            }
                            return;
                        }
                        if (r != null && r.accepted && r.socket != null) {
                            socket = r.socket;
                            startPermissionFlow();
                        } else {
                            socket = null;
                            String reason = (r != null && r.reason != null && !r.reason.trim().isEmpty())
                                    ? r.reason.trim()
                                    : "连接失败，请稍后重试";
                            connectFailed(gen, reason);
                        }
                    }
                });
            }
        }, "pc-sender-connect");
        t.setDaemon(true);
        t.start();
    }

    /** 握手失败/被拒绝：回到 IDLE 并展示 SenderClient 给出的原因。 */
    private void connectFailed(int gen, String reason) {
        if (gen != connectGen) {
            return;
        }
        if (state != UiState.CONNECTING && state != UiState.WAITING) {
            return;
        }
        state = UiState.IDLE;
        scanning = false;
        scanGen++;
        setScanningUi(false);
        updateUi();
        updateScanStatus();
        showError(reason);
        if (devices.isEmpty()) {
            startScan();
        }
    }

    private void updateConnectingUi(int titleRes, String sub) {
        if (connectingTitle != null) {
            connectingTitle.setText(titleRes);
        }
        if (connectingSub != null) {
            connectingSub.setText(sub);
        }
    }

    // =====================================================================
    // 录屏授权 → 前台保护服务 → 引擎
    // =====================================================================

    private void startPermissionFlow() {
        hideError();
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            abortAttempt(getString(R.string.send_projection_failed));
            return;
        }
        try {
            state = UiState.PERMISSION;
            updateConnectingUi(R.string.send_permission_title, getString(R.string.send_permission_sub));
            updateUi();
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
        } catch (Throwable t) {
            abortAttempt(getString(R.string.send_projection_failed));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_CAPTURE) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        if (state != UiState.PERMISSION && state != UiState.STARTING) {
            // 过期的授权结果：忽略。
            return;
        }
        if (resultCode != RESULT_OK || data == null) {
            if (state == UiState.PERMISSION) {
                abortAttempt(getString(R.string.send_permission_denied));
            }
            return;
        }

        // Android 14+：必须先启动 mediaProjection 前台服务并等待 startForeground 完成，
        // 之后才能 getMediaProjection()。awaitForeground 必须在后台线程调用。
        final Intent resultData = new Intent(data);
        final int resultCodeCopy = resultCode;
        final int attempt = connectGen;

        state = UiState.STARTING;
        updateConnectingUi(R.string.send_starting_title, getString(R.string.send_starting_sub));
        updateUi();
        hideError();

        try {
            ProjectionGuardService.start(this);
        } catch (Throwable t) {
            abortAttempt(getString(R.string.send_guard_failed));
            return;
        }

        if (executor == null || executor.isShutdown()) {
            abortAttempt(getString(R.string.send_guard_failed));
            return;
        }
        try {
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    final boolean ready;
                    try {
                        ready = ProjectionGuardService.awaitForeground(GUARD_AWAIT_MS);
                    } catch (Throwable t) {
                        mainHandler.post(new Runnable() {
                            @Override
                            public void run() {
                                if (attempt == connectGen && state == UiState.STARTING) {
                                    abortAttempt(getString(R.string.send_guard_failed));
                                }
                            }
                        });
                        return;
                    }
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isFinishing() || isDestroyed()) {
                                if (attempt == connectGen) {
                                    ProjectionGuardService.stop(SendActivity.this);
                                }
                                return;
                            }
                            if (attempt != connectGen) {
                                // 该次尝试已被取消/重置，收尾已在别处完成。
                                return;
                            }
                            if (state != UiState.STARTING) {
                                ProjectionGuardService.stop(SendActivity.this);
                                return;
                            }
                            if (!ready) {
                                abortAttempt(getString(R.string.send_guard_failed));
                                return;
                            }
                            startEngine(resultCodeCopy, resultData, attempt);
                        }
                    });
                }
            });
        } catch (Throwable t) {
            abortAttempt(getString(R.string.send_guard_failed));
        }
    }

    private void startEngine(int resultCode, Intent data, int attempt) {
        if (attempt != connectGen || state != UiState.STARTING) {
            ProjectionGuardService.stop(this);
            return;
        }
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        MediaProjection projection = null;
        if (mpm != null) {
            try {
                projection = mpm.getMediaProjection(resultCode, data);
            } catch (Throwable t) {
                projection = null;
            }
        }
        if (projection == null) {
            abortAttempt(getString(R.string.send_projection_failed));
            return;
        }
        final Socket sock = socket;
        socket = null;
        if (sock == null || sock.isClosed()) {
            try {
                projection.stop();
            } catch (Throwable ignored) {
                // ignore
            }
            abortAttempt(getString(R.string.send_stopped_remote));
            return;
        }
        mediaProjection = projection;

        final int session = ++sessionId;
        ScreenCaptureEngine.Listener listener = new ScreenCaptureEngine.Listener() {
            @Override
            public void onStarted(final int width, final int height) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (session != sessionId || state != UiState.SHARING) {
                            return;
                        }
                        if (width > 0 && height > 0) {
                            resolutionView.setText(width + " × " + height);
                        }
                    }
                });
            }

            @Override
            public void onStats(final long framesSent, final long bytesSent, final int fps,
                                final int width, final int height) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (session != sessionId || state != UiState.SHARING) {
                            return;
                        }
                        applyStats(framesSent, bytesSent, fps, width, height);
                    }
                });
            }

            @Override
            public void onError(final String message) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        handleEngineEnd(session, message);
                    }
                });
            }

            @Override
            public void onStopped(final String reason) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        handleEngineEnd(session, reason);
                    }
                });
            }
        };

        ScreenCaptureEngine eng = new ScreenCaptureEngine(getApplicationContext(), projection, sock, listener);
        engine = eng;

        lastStatsAt = 0L;
        lastStatsBytes = 0L;
        resetSharingValues();
        state = UiState.SHARING;
        hideError();
        hideManualError();
        updateUi();
        startTimer();
        keepScreenOn(true);

        try {
            eng.start();
        } catch (Throwable t) {
            abortAttempt(getString(R.string.send_projection_failed));
        }
    }

    /** 引擎回调 onError / onStopped：收尾、释放并展示原因。 */
    private void handleEngineEnd(int session, String reason) {
        if (session != sessionId || state != UiState.SHARING) {
            return;
        }
        sessionId++;
        teardownSession();
        scanning = false;
        scanGen++;
        setScanningUi(false);
        hideManualError();
        state = UiState.IDLE;
        updateUi();
        updateScanStatus();
        String msg = reason == null ? "" : reason.trim();
        if (msg.isEmpty()) {
            msg = getString(R.string.send_stopped_remote);
        }
        showError(msg);
        if (devices.isEmpty()) {
            startScan();
        }
    }

    private void applyStats(long framesSent, long bytesSent, int fps, int width, int height) {
        long now = SystemClock.elapsedRealtime();
        if (fpsView != null) {
            fpsView.setText(fps + " fps");
        }
        if (framesView != null) {
            framesView.setText(String.valueOf(framesSent));
        }
        if (lastStatsAt > 0L && now > lastStatsAt && bytesSent >= lastStatsBytes && bitrateView != null) {
            long dt = now - lastStatsAt;
            long deltaBytes = bytesSent - lastStatsBytes;
            long bps = deltaBytes * 8000L / dt;
            bitrateView.setText(formatBitrate(bps));
        }
        lastStatsAt = now;
        lastStatsBytes = bytesSent;
        if (width > 0 && height > 0 && resolutionView != null) {
            resolutionView.setText(width + " × " + height);
        }
    }

    private static String formatBitrate(long bps) {
        if (bps >= 1000000L) {
            return String.format(Locale.US, "%.1f Mbps", bps / 1000000.0);
        }
        if (bps >= 1000L) {
            return String.format(Locale.US, "%d kbps", bps / 1000L);
        }
        return bps + " bps";
    }

    private void resetSharingValues() {
        lastTimerText = "";
        if (timerView != null) {
            timerView.setText("00:00");
        }
        if (targetView != null) {
            targetView.setText(targetName == null || targetName.isEmpty()
                    ? getString(R.string.send_sharing_target_placeholder) : targetName);
        }
        if (fpsView != null) {
            fpsView.setText("—");
        }
        if (bitrateView != null) {
            bitrateView.setText("—");
        }
        if (framesView != null) {
            framesView.setText("0");
        }
        if (resolutionView != null) {
            resolutionView.setText("—");
        }
    }

    // =====================================================================
    // 状态机 / 停止 / 收尾
    // =====================================================================

    private void updateUi() {
        boolean idle = state == UiState.IDLE;
        boolean connecting = state == UiState.CONNECTING || state == UiState.WAITING
                || state == UiState.PERMISSION || state == UiState.STARTING;
        boolean sharing = state == UiState.SHARING;

        sectionDevices.setVisibility(idle ? View.VISIBLE : View.GONE);
        sectionConnecting.setVisibility(connecting ? View.VISIBLE : View.GONE);
        sectionSharing.setVisibility(sharing ? View.VISIBLE : View.GONE);

        if (connectingRings != null) {
            PulseRingsView rings = firstPulseRing(connectingRings);
            if (rings != null) {
                boolean waiting = state == UiState.WAITING || state == UiState.PERMISSION || state == UiState.STARTING;
                rings.setAccent(getColor(waiting ? R.color.violet : R.color.mint));
            }
        }

        if (lastRenderedState != state) {
            lastRenderedState = state;
            if (sendScroll != null) {
                sendScroll.post(new Runnable() {
                    @Override
                    public void run() {
                        sendScroll.scrollTo(0, 0);
                    }
                });
            }
        }
    }

    private static PulseRingsView firstPulseRing(View wrapper) {
        if (wrapper instanceof PulseRingsView) {
            return (PulseRingsView) wrapper;
        }
        if (wrapper instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) wrapper;
            for (int i = 0; i < g.getChildCount(); i++) {
                View child = g.getChildAt(i);
                if (child instanceof PulseRingsView) {
                    return (PulseRingsView) child;
                }
            }
        }
        return null;
    }

    private void startTimer() {
        shareStartElapsed = SystemClock.elapsedRealtime();
        lastTimerText = "";
        mainHandler.removeCallbacks(timerTick);
        mainHandler.post(timerTick);
    }

    private void stopTimer() {
        mainHandler.removeCallbacks(timerTick);
    }

    private void keepScreenOn(boolean on) {
        try {
            if (on) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        } catch (Throwable ignored) {
            // ignore
        }
    }

    /** 停止共享并回到设备列表（用户主动停止 / 通知栏停止）。 */
    private void stopSharing(boolean byUser) {
        if (state == UiState.IDLE) {
            return;
        }
        sessionId++;
        teardownSession();
        scanning = false;
        scanGen++;
        setScanningUi(false);
        hideManualError();
        hideError();
        state = UiState.IDLE;
        updateUi();
        updateScanStatus();
        if (byUser) {
            toast(getString(R.string.send_stopped));
        }
        if (devices.isEmpty()) {
            startScan();
        }
    }

    /** 取消连接/等待/授权中的尝试：回到设备列表。 */
    private void cancelAttempt() {
        if (state == UiState.CONNECTING || state == UiState.WAITING
                || state == UiState.PERMISSION || state == UiState.STARTING) {
            connectGen++;
            toast(getString(R.string.send_canceled));
            abortAttempt(null);
        }
    }

    /**
     * 在引擎启动前中止当前尝试（授权被拒、服务未就绪、取不到 MediaProjection、用户取消）。

     * @param message 非空时展示在错误横幅上；为 null 时保持静默（用于 toast 场景）
     */
    private void abortAttempt(String message) {
        sessionId++;
        teardownSession();
        scanning = false;
        scanGen++;
        setScanningUi(false);
        hideManualError();
        state = UiState.IDLE;
        updateUi();
        updateScanStatus();
        if (message != null && !message.isEmpty()) {
            showError(message);
        } else {
            hideError();
        }
        if (devices.isEmpty()) {
            startScan();
        }
    }

    /** 停止引擎、注销前台服务、释放 MediaProjection、关闭 socket、清理计时器与常亮标记。 */
    private void teardownSession() {
        ScreenCaptureEngine eng = engine;
        engine = null;
        if (eng != null) {
            try {
                eng.stop();
            } catch (Throwable ignored) {
                // ignore
            }
        }
        try {
            ProjectionGuardService.stop(this);
        } catch (Throwable ignored) {
            // ignore
        }
        releaseProjection();
        closeSocket();
        stopTimer();
        keepScreenOn(false);
    }

    private void releaseProjection() {
        MediaProjection p = mediaProjection;
        mediaProjection = null;
        if (p != null) {
            try {
                p.stop();
            } catch (Throwable ignored) {
                // ignore
            }
        }
    }

    private void closeSocket() {
        Socket s = socket;
        socket = null;
        if (s != null) {
            try {
                SenderClient.closeQuietly(s);
            } catch (Throwable ignored) {
                try {
                    s.close();
                } catch (Throwable ignored2) {
                    // ignore
                }
            }
        }
    }

    private void showError(String message) {
        if (errorBanner == null || errorText == null) {
            return;
        }
        String msg = message == null ? "" : message.trim();
        if (msg.isEmpty()) {
            msg = getString(R.string.send_stopped_remote);
        }
        errorText.setText(msg);
        errorBanner.setVisibility(View.VISIBLE);
        if (sendScroll != null) {
            sendScroll.post(new Runnable() {
                @Override
                public void run() {
                    sendScroll.smoothScrollTo(0, 0);
                }
            });
        }
    }

    private void hideError() {
        if (errorBanner != null) {
            errorBanner.setVisibility(View.GONE);
        }
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            View focus = getCurrentFocus();
            if (imm != null && focus != null) {
                imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
            }
            if (ipInput != null) {
                ipInput.clearFocus();
            }
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private void toast(String message) {
        try {
            Toast.makeText(getApplicationContext(), message, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
            // ignore
        }
    }

    @Override
    public void onBackPressed() {
        if (state == UiState.SHARING) {
            UiUtils.showConfirm(this,
                    getString(R.string.send_leave_confirm_title),
                    getString(R.string.send_leave_confirm_message),
                    getString(R.string.send_leave_confirm_ok),
                    true,
                    new Runnable() {
                        @Override
                        public void run() {
                            stopSharing(true);
                            finish();
                        }
                    });
            return;
        }
        if (state == UiState.CONNECTING || state == UiState.WAITING
                || state == UiState.PERMISSION || state == UiState.STARTING) {
            cancelAttempt();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        // 注意：onStop 不停止引擎（切到后台继续共享）；只有真正销毁时才释放。
        mainHandler.removeCallbacksAndMessages(null);
        unregisterStopReceiver();
        if (state != UiState.IDLE) {
            connectGen++;
            sessionId++;
            teardownSession();
            state = UiState.IDLE;
        }
        scanGen++;
        if (executor != null) {
            try {
                executor.shutdownNow();
            } catch (Throwable ignored) {
                // ignore
            }
            executor = null;
        }
        super.onDestroy();
    }
}
