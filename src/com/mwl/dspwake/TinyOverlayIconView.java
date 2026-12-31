package com.mwl.dspwake;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/**
 * Ultra-tiny independent pure-white monochrome thin-line overlay icon (28dp x 28dp window).
 * - Zero circle border, zero colored background, zero obstruction to the rest of the screen.
 * - Supports quick tap (action) and vertical drag (to smoothly nudge both icons up/down if ever needed).
 */
public final class TinyOverlayIconView extends View {
    public enum Kind {
        MIC,
        CLOSE
    }

    public interface Callback {
        void onTap();
        void onVerticalDrag(int deltaY);
    }

    private final Kind kind;
    private final Callback callback;
    private boolean muted = false;
    private boolean pressed = false;
    private float downRawY = 0f;
    private float lastRawY = 0f;
    private boolean dragging = false;

    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF micBody = new RectF();
    private final RectF micArc = new RectF();

    public TinyOverlayIconView(Context context, Kind kind, Callback callback) {
        super(context);
        this.kind = kind;
        this.callback = callback;
        setLayerType(LAYER_TYPE_SOFTWARE, null);

        iconPaint.setStyle(Paint.Style.STROKE);
        iconPaint.setStrokeCap(Paint.Cap.ROUND);
        iconPaint.setStrokeJoin(Paint.Join.ROUND);
        iconPaint.setStrokeWidth(dp(2.0f));
        iconPaint.setColor(0xFFFFFFFF);
        iconPaint.setShadowLayer(dp(3.8f), 0f, dp(1f), 0xB00F172A);

        pressPaint.setStyle(Paint.Style.FILL);
        pressPaint.setColor(0x28FFFFFF);
    }

    public void setMuted(boolean m) {
        if (this.muted != m) {
            this.muted = m;
            invalidate();
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressed = true;
                dragging = false;
                downRawY = event.getRawY();
                lastRawY = downRawY;
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                float rawY = event.getRawY();
                if (!dragging && Math.abs(rawY - downRawY) > dp(8)) {
                    dragging = true;
                }
                if (dragging && callback != null) {
                    int dy = Math.round(rawY - lastRawY);
                    if (dy != 0) {
                        callback.onVerticalDrag(dy);
                        lastRawY = rawY;
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
                pressed = false;
                invalidate();
                if (!dragging && callback != null) {
                    callback.onTap();
                }
                dragging = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                pressed = false;
                dragging = false;
                invalidate();
                return false;
            default:
                return false;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float cx = getWidth() * 0.5f;
        float cy = getHeight() * 0.5f;
        if (cx <= 0 || cy <= 0) return;

        if (pressed) {
            canvas.drawCircle(cx, cy, Math.min(cx, cy) * 0.9f, pressPaint);
        }

        if (kind == Kind.MIC) {
            float s = dp(10.4f);
            iconPaint.setAlpha(muted ? 150 : 228);
            micBody.set(cx - s * 0.34f, cy - s * 0.85f, cx + s * 0.34f, cy + s * 0.22f);
            canvas.drawRoundRect(micBody, s * 0.34f, s * 0.34f, iconPaint);
            micArc.set(cx - s * 0.68f, cy - s * 0.42f, cx + s * 0.68f, cy + s * 0.60f);
            canvas.drawArc(micArc, 0f, 180f, false, iconPaint);
            canvas.drawLine(cx, cy + s * 0.60f, cx, cy + s * 0.95f, iconPaint);
            if (muted) {
                canvas.drawLine(cx - s * 0.85f, cy - s * 0.85f, cx + s * 0.85f, cy + s * 0.85f, iconPaint);
            }
        } else {
            float s = dp(8.0f);
            iconPaint.setAlpha(228);
            canvas.drawLine(cx - s, cy - s, cx + s, cy + s, iconPaint);
            canvas.drawLine(cx + s, cy - s, cx - s, cy + s, iconPaint);
        }
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
