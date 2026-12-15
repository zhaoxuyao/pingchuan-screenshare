package com.pingchuan.screenshare.ui.widget;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * Decorative expanding "radar" rings with a soft glowing core.
 * Used for scanning / waiting / radar visuals. Cheap: one invalidate per frame.
 */
public class PulseRingsView extends View {

    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int ringColor = 0xFF5EEAD4;
    private int coreColor = 0xFF5EEAD4;
    private int ringCount = 3;
    private long durationMs = 2600L;
    private float phase = 0f;

    private ValueAnimator animator;
    private boolean autoStart = true;

    public PulseRingsView(Context context) {
        this(context, null);
    }

    public PulseRingsView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public PulseRingsView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(dp(1.4f));
        ringPaint.setColor(ringColor);
        corePaint.setStyle(Paint.Style.FILL);
        corePaint.setColor(coreColor);
        haloPaint.setStyle(Paint.Style.FILL);
        setWillNotDraw(false);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }

    public void setRingColor(int color) {
        ringColor = color;
        ringPaint.setColor(color);
        invalidate();
    }

    public void setCoreColor(int color) {
        coreColor = color;
        corePaint.setColor(color);
        invalidate();
    }

    public void setAccent(int color) {
        setRingColor(color);
        setCoreColor(color);
    }

    public void setRingCount(int count) {
        ringCount = Math.max(1, count);
        invalidate();
    }

    public void setDurationMs(long ms) {
        if (ms > 0) {
            durationMs = ms;
            if (animator != null) {
                animator.setDuration(ms);
            }
        }
    }

    /** Disable auto start when the view is attached (e.g. when hidden and shown manually). */
    public void setAutoStart(boolean enabled) {
        autoStart = enabled;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (autoStart && getVisibility() == VISIBLE) {
            start();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        boolean shown = visibility == VISIBLE && getVisibility() == VISIBLE;
        if (shown) {
            if (isAttachedToWindow() && autoStart) {
                start();
            }
        } else {
            stop();
        }
    }

    public void start() {
        if (animator == null) {
            animator = ValueAnimator.ofFloat(0f, 1f);
            animator.setDuration(durationMs);
            animator.setRepeatCount(ValueAnimator.INFINITE);
            animator.setInterpolator(new LinearInterpolator());
            animator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator animation) {
                    phase = (Float) animation.getAnimatedValue();
                    invalidate();
                }
            });
        }
        if (!animator.isStarted()) {
            animator.start();
        }
    }

    public void stop() {
        if (animator != null) {
            animator.cancel();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float cx = w / 2f;
        float cy = h / 2f;
        float maxR = Math.min(w, h) / 2f;
        float coreR = Math.max(dp(2.6f), maxR * 0.14f);

        // Soft halo around the core.
        haloPaint.setColor(Color.argb(46, Color.red(coreColor), Color.green(coreColor), Color.blue(coreColor)));
        canvas.drawCircle(cx, cy, coreR * 2.1f, haloPaint);

        // Expanding rings, evenly offset in phase.
        float minR = coreR * 1.25f;
        float maxRingR = maxR * 0.94f;
        for (int i = 0; i < ringCount; i++) {
            float p = (phase + (float) i / ringCount) % 1f;
            float radius = minR + (maxRingR - minR) * p;
            float alpha = (1f - p) * (1f - p) * 190f + 12f;
            int a = Math.min(255, Math.round(alpha));
            ringPaint.setColor(Color.argb(a, Color.red(ringColor), Color.green(ringColor), Color.blue(ringColor)));
            canvas.drawCircle(cx, cy, radius, ringPaint);
        }

        // Bright core dot.
        canvas.drawCircle(cx, cy, coreR, corePaint);
    }
}
