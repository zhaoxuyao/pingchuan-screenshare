package com.pingchuan.screenshare.ui;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.View;
import android.view.Window;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.view.animation.DecelerateInterpolator;

import com.pingchuan.screenshare.R;

/**
 * Landing screen: brand + slogan, two primary action cards (send / receive),
 * footer promise and usage tips.
 */
public class HomeActivity extends Activity {

    private View glowView;
    private ObjectAnimator glowPulse;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);

        Window window = getWindow();
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(getColor(R.color.bg_deep));

        final View scroll = findViewById(R.id.home_scroll);
        scroll.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public android.view.WindowInsets onApplyWindowInsets(View v, android.view.WindowInsets insets) {
                v.setPadding(
                        insets.getSystemWindowInsetLeft(),
                        insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(),
                        insets.getSystemWindowInsetBottom());
                return insets;
            }
        });

        View sendCard = findViewById(R.id.home_send_card);
        View receiveCard = findViewById(R.id.home_receive_card);
        sendCard.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(HomeActivity.this, SendActivity.class));
            }
        });
        receiveCard.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(HomeActivity.this, ReceiveActivity.class));
            }
        });

        // Entrance animation.
        final View content = findViewById(R.id.home_content);
        content.setAlpha(0f);
        content.setTranslationY(UiUtils.dp(this, 18));
        content.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(460)
                .setInterpolator(new DecelerateInterpolator())
                .start();

        // Cheap ambient glow behind the logo (animator lifecycle managed in onResume/onPause/onDestroy).
        glowView = findViewById(R.id.home_logo_glow);
        if (glowView != null) {
            glowView.setAlpha(0.55f);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        startGlowPulse();
        final View content = findViewById(R.id.home_content);
        if (content != null && content.getAlpha() == 1f && content.getTranslationY() == 0f) {
            // Returning from a child screen: subtle re-entry so the app feels alive.
            content.setAlpha(0.0f);
            content.animate().alpha(1f).setDuration(240).start();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopGlowPulse();
    }

    @Override
    protected void onDestroy() {
        stopGlowPulse();
        super.onDestroy();
    }

    private void startGlowPulse() {
        if (glowView == null || glowPulse != null) {
            return;
        }
        glowPulse = ObjectAnimator.ofFloat(glowView, View.ALPHA, 0.5f, 0.95f, 0.5f);
        glowPulse.setDuration(3200);
        glowPulse.setRepeatCount(ValueAnimator.INFINITE);
        glowPulse.setInterpolator(new AccelerateDecelerateInterpolator());
        glowPulse.start();
    }

    private void stopGlowPulse() {
        if (glowPulse != null) {
            glowPulse.cancel();
            glowPulse = null;
        }
    }
}
