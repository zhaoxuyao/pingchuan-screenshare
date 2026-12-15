package com.pingchuan.screenshare.ui.widget;

import android.content.Context;
import android.util.AttributeSet;
import android.view.SurfaceView;

/**
 * SurfaceView that aspect-fits the incoming video inside the space offered by its parent.
 * The measured size is the fitted video rectangle; place it with layout_gravity="center"
 * inside a FrameLayout and the video is letterboxed without any scaling distortion.
 */
public class VideoSurfaceView extends SurfaceView {

    private int videoWidth;
    private int videoHeight;

    public VideoSurfaceView(Context context) {
        this(context, null);
    }

    public VideoSurfaceView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public VideoSurfaceView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    /** Called from the main thread when the decoder reports a new video size (or 0,0 to reset). */
    public void setVideoSize(int width, int height) {
        if (width <= 0 || height <= 0) {
            if (videoWidth != 0 || videoHeight != 0) {
                videoWidth = 0;
                videoHeight = 0;
                requestLayout();
            }
            return;
        }
        if (videoWidth != width || videoHeight != height) {
            videoWidth = width;
            videoHeight = height;
            requestLayout();
        }
    }

    public void clearVideoSize() {
        setVideoSize(0, 0);
    }

    public int getVideoWidth() {
        return videoWidth;
    }

    public int getVideoHeight() {
        return videoHeight;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        if (videoWidth <= 0 || videoHeight <= 0 || w <= 0 || h <= 0) {
            // No video yet: fill the offered area; the surface is not visible until streaming.
            setMeasuredDimension(w, h);
            return;
        }
        float aspect = (float) videoWidth / (float) videoHeight;
        int fitW = w;
        int fitH = Math.round(w / aspect);
        if (fitH > h) {
            fitH = h;
            fitW = Math.round(h * aspect);
        }
        fitW = Math.max(1, Math.min(w, fitW));
        fitH = Math.max(1, Math.min(h, fitH));
        setMeasuredDimension(fitW, fitH);
    }
}
