package com.pingchuan.screenshare.ui;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.TextView;

import com.pingchuan.screenshare.R;

/** Small shared UI helpers (framework only). */
public final class UiUtils {

    private UiUtils() {
    }

    public static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    /**
     * Styled confirmation dialog matching the dark PingChuan design.
     *
     * @param destructive true for a red confirm button, false for mint
     * @param onConfirm   invoked on the main thread after the dialog is dismissed
     */
    public static void showConfirm(Activity activity, String title, String message,
                                   String okText, boolean destructive, final Runnable onConfirm) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        final Dialog dialog = new Dialog(activity, R.style.Theme_PingChuan_Dialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setContentView(R.layout.dialog_confirm);
        dialog.setCanceledOnTouchOutside(true);

        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int screenWidth = activity.getResources().getDisplayMetrics().widthPixels;
            int width = Math.min(dp(activity, 420), screenWidth - dp(activity, 48));
            window.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
        }

        TextView titleView = dialog.findViewById(R.id.dialog_title);
        TextView messageView = dialog.findViewById(R.id.dialog_message);
        TextView cancelView = dialog.findViewById(R.id.dialog_cancel);
        TextView okView = dialog.findViewById(R.id.dialog_ok);

        titleView.setText(title);
        messageView.setText(message);
        okView.setText(okText);
        if (destructive) {
            okView.setBackgroundResource(R.drawable.bg_btn_danger);
            okView.setTextColor(activity.getColor(R.color.danger_light));
        } else {
            okView.setBackgroundResource(R.drawable.bg_btn_mint);
            okView.setTextColor(activity.getColor(R.color.text_on_mint));
        }

        cancelView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });
        okView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                if (onConfirm != null) {
                    onConfirm.run();
                }
            }
        });

        // The dialog lives in its own window; if the hosting Activity is destroyed (back, rotation,
        // finish from another path) dismiss it so the window is not leaked. The watcher is registered
        // before show() and unregistered as soon as the dialog is dismissed.
        final Application app = activity.getApplication();
        final Application.ActivityLifecycleCallbacks watcher = new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity a, Bundle savedInstanceState) {
            }

            @Override
            public void onActivityStarted(Activity a) {
            }

            @Override
            public void onActivityResumed(Activity a) {
            }

            @Override
            public void onActivityPaused(Activity a) {
            }

            @Override
            public void onActivityStopped(Activity a) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity a, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity a) {
                if (a == activity && dialog.isShowing()) {
                    try {
                        dialog.dismiss();
                    } catch (RuntimeException ignored) {
                        // Window already gone with the Activity.
                    }
                }
            }
        };
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (app != null) {
                    try {
                        app.unregisterActivityLifecycleCallbacks(watcher);
                    } catch (RuntimeException ignored) {
                        // already unregistered
                    }
                }
            }
        });
        if (app != null) {
            app.registerActivityLifecycleCallbacks(watcher);
        }
        try {
            dialog.show();
        } catch (RuntimeException e) {
            // Activity window went away between the check above and show(); do not leak the watcher.
            if (app != null) {
                try {
                    app.unregisterActivityLifecycleCallbacks(watcher);
                } catch (RuntimeException ignored) {
                    // nothing to do
                }
            }
        }
    }
}
