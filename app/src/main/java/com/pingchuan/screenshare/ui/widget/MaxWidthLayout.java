package com.pingchuan.screenshare.ui.widget;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.LinearLayout;

/**
 * A vertical LinearLayout that caps its width on large screens (tablets / landscape)
 * so content stays centred and readable instead of stretching edge to edge.
 */
public class MaxWidthLayout extends LinearLayout {

    private int maxWidthPx;

    public MaxWidthLayout(Context context) {
        this(context, null);
    }

    public MaxWidthLayout(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public MaxWidthLayout(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        maxWidthPx = Math.round(560f * context.getResources().getDisplayMetrics().density);
    }

    public void setMaxWidthDp(int dp) {
        if (dp > 0) {
            maxWidthPx = Math.round(dp * getResources().getDisplayMetrics().density);
            requestLayout();
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int mode = MeasureSpec.getMode(widthMeasureSpec);
        int size = MeasureSpec.getSize(widthMeasureSpec);
        if (mode != MeasureSpec.UNSPECIFIED && maxWidthPx > 0 && size > maxWidthPx) {
            widthMeasureSpec = MeasureSpec.makeMeasureSpec(maxWidthPx, MeasureSpec.EXACTLY);
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }
}
