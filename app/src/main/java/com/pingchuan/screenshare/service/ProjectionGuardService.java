package com.pingchuan.screenshare.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;

import com.pingchuan.screenshare.R;
import com.pingchuan.screenshare.ui.SendActivity;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 前台账本服务：仅用于满足 Android 10+/14 对 MediaProjection 必须处于 mediaProjection 类型前台服务的要求，
 * 采集/编码由 SendActivity 进程内的 ScreenCaptureEngine 完成。通知提供「停止共享」入口。
 */
public final class ProjectionGuardService extends Service {

    public static final String ACTION_STOP_SHARE = "com.pingchuan.screenshare.ACTION_STOP_SHARE";

    private static final String ACTION_STOP_FROM_NOTIFICATION =
            "com.pingchuan.screenshare.action.STOP_FROM_NOTIFICATION";
    private static final String CHANNEL_ID = "pingchuan_sharing";
    private static final int NOTIFICATION_ID = 0x51A1;

    private static volatile CountDownLatch foregroundLatch = new CountDownLatch(1);
    private static volatile boolean foregroundReady = false;

    /**
     * 启动守护服务。必须在用户同意录屏授权（onActivityResult RESULT_OK）之后调用：
     * Android 14+ 要求先获得用户授权，才能启动 mediaProjection 类型的前台服务。
     */
    public static void start(Context ctx) {
        if (ctx == null) return;
        foregroundReady = false;
        foregroundLatch = new CountDownLatch(1);
        Intent i = new Intent(ctx.getApplicationContext(), ProjectionGuardService.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.getApplicationContext().startForegroundService(i);
            } else {
                ctx.getApplicationContext().startService(i);
            }
        } catch (Throwable ignored) {
            // 极少数 ROM 限制后台启动前台服务；awaitForeground 会返回 false，由 UI 报错。
        }
    }

    /**
     * 等待 startForeground() 真正执行完成（onStartCommand 内）。同进程静态 latch，
     * 供 SendActivity 在 start() 之后、getMediaProjection()/createVirtualDisplay() 之前调用。
     * 建议在后台线程调用，避免阻塞主线程。
     */
    public static boolean awaitForeground(long timeoutMs) {
        try {
            foregroundLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return foregroundReady;
    }

    public static void stop(Context ctx) {
        if (ctx == null) return;
        try {
            ctx.getApplicationContext().stopService(
                    new Intent(ctx.getApplicationContext(), ProjectionGuardService.class));
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "屏幕共享",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("屏幕共享进行中的常驻通知");
            ch.setShowBadge(false);
            ch.enableVibration(false);
            ch.setSound(null, null);
            nm.createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP_FROM_NOTIFICATION.equals(action)) {
            // 通知栏「停止共享」：显式包内广播给 SendActivity，再结束自己。
            try {
                Intent stop = new Intent(ACTION_STOP_SHARE);
                stop.setPackage(getPackageName());
                sendBroadcast(stop);
            } catch (Throwable ignored) {
            }
            stopSelf();
            return START_NOT_STICKY;
        }

        boolean ok = false;
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                startForeground(NOTIFICATION_ID, buildNotification(),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
                ok = true;
            } catch (Throwable t) {
                // API 29+ 带类型失败时不降级为无类型前台服务，避免系统拒绝或行为不一致。
            }
        } else {
            // API 26-28 没有三参数重载，显式走两参数版本（不依赖捕获 NoSuchMethodError）。
            try {
                startForeground(NOTIFICATION_ID, buildNotification());
                ok = true;
            } catch (Throwable t) {
                // ok 保持 false，交由 awaitForeground 超时后 UI 报错。
            }
        }
        if (ok) {
            foregroundReady = true;
            foregroundLatch.countDown();
        } else {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, SendActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            piFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentPi = PendingIntent.getActivity(this, 1, open, piFlags);

        Intent stop = new Intent(this, ProjectionGuardService.class);
        stop.setAction(ACTION_STOP_FROM_NOTIFICATION);
        PendingIntent stopPi = PendingIntent.getService(this, 2, stop, piFlags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        int iconRes;
        try {
            iconRes = R.drawable.ic_stat_cast;
        } catch (Throwable t) {
            iconRes = android.R.drawable.ic_menu_share;
        }
        b.setSmallIcon(iconRes)
                .setContentTitle("屏传正在共享屏幕")
                .setContentText("点击返回共享页面；离开本应用仍会继续共享")
                .setContentIntent(contentPi)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        try {
            b.addAction(new Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "停止共享", stopPi).build());
        } catch (Throwable ignored) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            b.setColor(0xFF5EEAD4);
        }
        return b.build();
    }

    @Override
    public void onDestroy() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
