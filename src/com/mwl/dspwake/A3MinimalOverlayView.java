package com.mwl.dspwake;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

/**
 * Pure visual-only (FLAG_NOT_TOUCHABLE -> 100% touch-through!) Google Gemini bottom overlay (v2.3.0):
 * - ZERO per-frame Shader/array allocation in onDraw (reuses pre-built Shaders + Matrix transforms)
 *   and caps refresh at silky 30fps -> eliminates main-thread GC & GPU lag!
 * - +15% richer opacity (crisper jewel-like colorful Gemini star, luminous rimmed orb, feathered mist)
 *   while keeping zero straight horizontal edge lines.
 */
public final class A3MinimalOverlayView extends View {
    public enum State {
        CONNECTING,
        LISTENING,
        THINKING,
        SPEAKING,
        MUTED,
        ERROR
    }

    private static final long FRAME_INTERVAL_MS = 33L; // Silky 30fps, 70% lighter than 60fps

    private State state = State.CONNECTING;
    private volatile float targetLevel = 0f;
    private float smoothLevel = 0f;
    private float phase = 0f;
    private float scanFlash = 0f;
    private long lastFrameMs = 0L;
    private boolean animating = false;
    private String caption = "";

    private int cachedW = 0;
    private int cachedH = 0;
    private State cachedShaderState = null;

    // Pre-built reusable shaders (zero allocation in onDraw!)
    private RadialGradient mistShader1;
    private RadialGradient mistShader2;
    private RadialGradient mistShaderMid;
    private LinearGradient orbFillShader;
    private LinearGradient orbRimShader;
    private LinearGradient starFillShader;
    private RadialGradient starShineShader;
    private final Matrix shaderMatrix = new Matrix();

    private final Paint mistPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint orbFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint orbRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint starFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint starShinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint captionPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path blobPath = new Path();
    private final Path starPath = new Path();

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (!animating) return;
            invalidate();
            postDelayed(this, FRAME_INTERVAL_MS);
        }
    };

    public A3MinimalOverlayView(Context context) {
        super(context);
        setLayerType(LAYER_TYPE_HARDWARE, null);

        orbRimPaint.setStyle(Paint.Style.STROKE);
        orbRimPaint.setStrokeWidth(dp(1.4f));

        starFillPaint.setStyle(Paint.Style.FILL);
        starShinePaint.setStyle(Paint.Style.FILL);

        captionPaint.setTextAlign(Paint.Align.CENTER);
        captionPaint.setTextSize(dp(12.2f));
        captionPaint.setColor(0xF5FFFFFF);
        captionPaint.setShadowLayer(dp(4.5f), 0f, dp(1f), 0xC80A1020);
    }

    public void setState(State s) {
        if (this.state != s) {
            this.state = s;
            cachedShaderState = null; // Rebuild cached shaders only on state change
        }
    }

    public State getState() {
        return state;
    }

    public void setAudioLevel(float level01) {
        this.targetLevel = Math.max(0f, Math.min(1f, level01));
    }

    public void setCaption(String text) {
        this.caption = text != null ? text.trim() : "";
    }

    public void triggerScanFlash() {
        this.scanFlash = 1.0f;
    }

    public void start() {
        if (animating) return;
        animating = true;
        lastFrameMs = SystemClock.uptimeMillis();
        removeCallbacks(ticker);
        post(ticker);
    }

    public void stop() {
        animating = false;
        removeCallbacks(ticker);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        start();
    }

    @Override
    protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    private void rebuildShaders(int w, int h) {
        cachedW = w;
        cachedH = h;
        cachedShaderState = state;

        int c0, c1, c2, c3;
        switch (state) {
            case THINKING:
                c0 = 0xFF8B5CF6; c1 = 0xFFEC4899; c2 = 0xFF38BDF8; c3 = 0xFFF59E0B;
                break;
            case SPEAKING:
                c0 = 0xFF1A73E8; c1 = 0xFF2DD4BF; c2 = 0xFF8B5CF6; c3 = 0xFFEC4899;
                break;
            case MUTED:
                c0 = 0xFF64748B; c1 = 0xFF94A3B8; c2 = 0xFFCBD5E1; c3 = 0xFF475569;
                break;
            case ERROR:
                c0 = 0xFFFB7185; c1 = 0xFFF43F5E; c2 = 0xFFFDA4AF; c3 = 0xFFF59E0B;
                break;
            case CONNECTING:
            case LISTENING:
            default:
                c0 = 0xFF4285F4; c1 = 0xFF24C1E0; c2 = 0xFF9B72CB; c3 = 0xFFD96570;
                break;
        }

        // +10% more transparent airy glow (zero hard horizontal edge)
        float r1 = Math.min(w * 0.52f, h * 0.70f);
        mistShader1 = new RadialGradient(
                0f, 0f, r1,
                new int[]{applyAlpha(c0, 184), applyAlpha(c1, 118), applyAlpha(c0, 30), Color.TRANSPARENT},
                new float[]{0.00f, 0.34f, 0.70f, 1.00f},
                Shader.TileMode.CLAMP);

        float r2 = Math.min(w * 0.50f, h * 0.66f);
        mistShader2 = new RadialGradient(
                0f, 0f, r2,
                new int[]{applyAlpha(c2, 174), applyAlpha(c3, 100), applyAlpha(c2, 26), Color.TRANSPARENT},
                new float[]{0.00f, 0.36f, 0.70f, 1.00f},
                Shader.TileMode.CLAMP);

        float rMid = Math.min(w * 0.40f, h * 0.52f);
        mistShaderMid = new RadialGradient(
                0f, 0f, rMid,
                new int[]{applyAlpha(c1, 138), applyAlpha(c2, 64), applyAlpha(c0, 16), Color.TRANSPARENT},
                new float[]{0.00f, 0.45f, 0.80f, 1.00f},
                Shader.TileMode.CLAMP);

        // Enlarged 31.2dp orb with +10% higher transparency (~74% airy liquid glass)
        float orbR = dp(31.2f);
        orbFillShader = new LinearGradient(
                -orbR, -orbR, orbR, orbR,
                new int[]{0xC2FFFFFF, 0xB2E0F2FE, 0xB6C4B5FD, 0xBC93C5FD},
                new float[]{0.00f, 0.42f, 0.76f, 1.00f},
                Shader.TileMode.CLAMP);

        orbRimShader = new LinearGradient(
                -orbR, -orbR, orbR, orbR,
                new int[]{0xE6FFFFFF, applyAlpha(c1, 228), applyAlpha(c2, 232), 0xE6FFFFFF},
                new float[]{0.00f, 0.35f, 0.70f, 1.00f},
                Shader.TileMode.CLAMP);

        float starR = dp(17.0f);
        int starA = state == State.MUTED ? 195 : 230;
        starFillShader = new LinearGradient(
                -starR, -starR, starR, starR,
                new int[]{applyAlpha(c0, starA), applyAlpha(c1, starA), applyAlpha(c2, starA), applyAlpha(c3, starA)},
                new float[]{0.00f, 0.32f, 0.68f, 1.00f},
                Shader.TileMode.CLAMP);

        starShineShader = new RadialGradient(
                -starR * 0.15f, -starR * 0.15f, starR * 0.75f,
                new int[]{0x84FFFFFF, Color.TRANSPARENT},
                new float[]{0f, 1f},
                Shader.TileMode.CLAMP);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        if (w != cachedW || h != cachedH || cachedShaderState != state) {
            rebuildShaders(w, h);
        }

        long now = SystemClock.uptimeMillis();
        float dt = lastFrameMs == 0L ? 0.033f : Math.min(0.06f, (now - lastFrameMs) / 1000f);
        lastFrameMs = now;

        float tgt = (state == State.MUTED || state == State.ERROR) ? 0f : targetLevel;
        smoothLevel += (tgt - smoothLevel) * (tgt > smoothLevel ? 0.38f : 0.14f);
        if (scanFlash > 0f) {
            scanFlash = Math.max(0f, scanFlash - dt * 2.4f);
        }

        float speed;
        switch (state) {
            case CONNECTING: speed = 2.0f; break;
            case THINKING: speed = 3.1f; break;
            case SPEAKING: speed = 2.1f + smoothLevel * 1.9f; break;
            case MUTED: speed = 0.55f; break;
            case ERROR: speed = 0.85f; break;
            case LISTENING:
            default: speed = 1.35f + smoothLevel * 1.65f; break;
        }
        phase += dt * speed;

        float cx = w * 0.5f;
        float orbCy = h - dp(62);
        float driftX = (float) Math.sin(phase * 0.85f) * w * 0.13f;
        float driftY = (float) Math.cos(phase * 0.7f) * dp(6);
        int mistAlpha = Math.min(255, (int) ((0.80f + smoothLevel * 0.14f + scanFlash * 0.12f) * 255));

        // 1. Feathered mist clouds (zero allocations, purely matrix-translated!)
        float r1 = Math.min(w * 0.52f, h * 0.70f);
        float c1x = cx - dp(38) + driftX;
        float c1y = h - dp(24) + driftY;
        shaderMatrix.setTranslate(c1x, c1y);
        mistShader1.setLocalMatrix(shaderMatrix);
        mistPaint.setShader(mistShader1);
        mistPaint.setAlpha(mistAlpha);
        canvas.drawCircle(c1x, c1y, r1, mistPaint);

        float r2 = Math.min(w * 0.50f, h * 0.66f);
        float c2x = cx + dp(40) - driftX;
        float c2y = h - dp(26) - driftY;
        shaderMatrix.setTranslate(c2x, c2y);
        mistShader2.setLocalMatrix(shaderMatrix);
        mistPaint.setShader(mistShader2);
        mistPaint.setAlpha(mistAlpha);
        canvas.drawCircle(c2x, c2y, r2, mistPaint);

        float rMid = Math.min(w * 0.40f, h * 0.52f);
        shaderMatrix.setTranslate(cx, orbCy);
        mistShaderMid.setLocalMatrix(shaderMatrix);
        mistPaint.setShader(mistShaderMid);
        mistPaint.setAlpha(mistAlpha);
        canvas.drawCircle(cx, orbCy, rMid, mistPaint);

        // 2. +30% enlarged ~85% luminous liquid-glass rimmed orb (zero shader allocations!)
        float baseR = dp(31.2f) * (1f + smoothLevel * 0.14f);
        buildOrganicOrb(baseR);

        canvas.save();
        canvas.translate(cx, orbCy);
        orbFillPaint.setShader(orbFillShader);
        canvas.drawPath(blobPath, orbFillPaint);

        shaderMatrix.setRotate((float) Math.toDegrees(phase * 0.9f));
        orbRimShader.setLocalMatrix(shaderMatrix);
        orbRimPaint.setShader(orbRimShader);
        canvas.drawPath(blobPath, orbRimPaint);

        // 3. +30% enlarged vibrant colorful Google Gemini 4-point star inside the orb
        float starR = baseR * (0.52f + smoothLevel * 0.08f);
        canvas.rotate((float) Math.toDegrees(Math.sin(phase * 0.85f) * 0.06f));
        traceGeminiStar(starPath, starR);

        shaderMatrix.setRotate((float) Math.toDegrees(phase * 1.25f));
        starFillShader.setLocalMatrix(shaderMatrix);
        starFillPaint.setShader(starFillShader);
        canvas.drawPath(starPath, starFillPaint);

        starShinePaint.setShader(starShineShader);
        canvas.drawPath(starPath, starShinePaint);
        canvas.restore();

        // 4. Whisper-quiet 1-line translucent caption
        if (!caption.isEmpty()) {
            String shown = caption.length() > 26 ? ("…" + caption.substring(caption.length() - 25)) : caption;
            canvas.drawText(shown, cx, orbCy - baseR - dp(16), captionPaint);
        }
    }

    private void buildOrganicOrb(float baseR) {
        blobPath.reset();
        int steps = 48;
        float amp = 0.032f + smoothLevel * 0.052f + (state == State.THINKING ? 0.022f : 0f);
        for (int i = 0; i <= steps; i++) {
            double ang = (i * 2.0 * Math.PI) / steps;
            double deform = 1.0
                    + amp * Math.sin(3 * ang + phase * 1.35)
                    + (amp * 0.55) * Math.cos(5 * ang - phase * 1.65);
            float r = (float) (baseR * deform);
            float x = (float) (Math.cos(ang) * r);
            float y = (float) (Math.sin(ang) * r);
            if (i == 0) blobPath.moveTo(x, y);
            else blobPath.lineTo(x, y);
        }
        blobPath.close();
    }

    private static void traceGeminiStar(Path p, float r) {
        p.reset();
        p.moveTo(0f, -r);
        p.cubicTo(r * 0.08f, -r * 0.34f, r * 0.34f, -r * 0.08f, r, 0f);
        p.cubicTo(r * 0.34f, r * 0.08f, r * 0.08f, r * 0.34f, 0f, r);
        p.cubicTo(-r * 0.08f, r * 0.34f, -r * 0.34f, r * 0.08f, -r, 0f);
        p.cubicTo(-r * 0.34f, -r * 0.08f, -r * 0.08f, -r * 0.34f, 0f, -r);
        p.close();
    }

    private static int applyAlpha(int color, int alpha) {
        int a = Math.max(0, Math.min(255, alpha));
        return (color & 0x00FFFFFF) | (a << 24);
    }

    private float dp(float v) {
        return v * getResources().getDisplayMetrics().density;
    }
}
