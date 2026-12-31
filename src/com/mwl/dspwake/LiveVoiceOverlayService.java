package com.mwl.dspwake;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Multi-window zero-occlusion always-on-top Gemini Live voice service (v2.2.0):
 * 1. Bottom visual window (feathered mist + 40% translucent rimmed colorful Gemini star orb):
 *    FLAG_NOT_TOUCHABLE -> 100% touch-through! Taps pass straight through to WeChat input bar,
 *    MIUI "允许" buttons, and Amap navigation!
 * 2. Two ultra-tiny (28dp x 28dp) pure-white monochrome windows on the lower-right safe edge
 *    (Mic mute + Close X, nudged comfortably lower right above bottom app bars, vertically draggable).
 * 3. Runs ONLY while active call is open; 15s silence auto-close tears down everything -> 0% idle battery.
 */
public final class LiveVoiceOverlayService extends Service {
    private static final String TAG = "DspLiveOverlaySvc";
    private static final String CHANNEL_ID = "dsp_gemini_live_call";
    private static final int NOTIF_ID = 4201;

    private static volatile LiveVoiceOverlayService sInstance;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger activeToolCount = new AtomicInteger(0);

    private WindowManager windowManager;
    private A3MinimalOverlayView visualView;
    private TinyOverlayIconView micView;
    private TinyOverlayIconView closeView;
    private WindowManager.LayoutParams micLp;
    private WindowManager.LayoutParams closeLp;

    private AudioEngine audioEngine;
    private GeminiLiveClient liveClient;

    private final StringBuilder userCaptionBuf = new StringBuilder();
    private final StringBuilder modelCaptionBuf = new StringBuilder();
    private boolean showingModelCaption = false;
    private boolean isMuted = false;
    private boolean closing = false;
    private boolean pendingVoiceExit = false;
    private boolean capturingGreetingTurn = false;
    private String greetingCaptureVoice = "Fola";
    private final java.io.ByteArrayOutputStream greetingCaptureBuf = new java.io.ByteArrayOutputStream();
    private volatile long lastActivityElapsedMs = 0L;

    private final Runnable idleWatchdog = new Runnable() {
        @Override
        public void run() {
            if (closing) return;
            long timeoutMs = Prefs.getIdleTimeoutSec(LiveVoiceOverlayService.this) * 1000L;
            boolean busy = activeToolCount.get() > 0
                    || (audioEngine != null && audioEngine.isPlaying())
                    || (visualView != null && visualView.getState() == A3MinimalOverlayView.State.CONNECTING);
            if (busy) {
                touchActivity();
            } else {
                long idle = SystemClock.elapsedRealtime() - lastActivityElapsedMs;
                if (idle >= timeoutMs) {
                    Log.i(TAG, "Idle timeout reached (" + (idle / 1000) + "s), auto-closing overlay");
                    Prefs.appendLog(LiveVoiceOverlayService.this, "静默 " + (timeoutMs / 1000) + " 秒自动退出");
                    dismissGracefully();
                    return;
                }
            }
            mainHandler.postDelayed(this, 1000L);
        }
    };

    private final Runnable clearCaptionTask = () -> {
        if (!closing && visualView != null && visualView.getState() == A3MinimalOverlayView.State.LISTENING) {
            visualView.setCaption("");
        }
    };

    public static void startOverlay(Context ctx) {
        Intent i = new Intent(ctx.getApplicationContext(), LiveVoiceOverlayService.class);
        if (Build.VERSION.SDK_INT >= 26) {
            ctx.getApplicationContext().startForegroundService(i);
        } else {
            ctx.getApplicationContext().startService(i);
        }
    }

    public static void stopOverlay(Context ctx) {
        LiveVoiceOverlayService svc = sInstance;
        if (svc != null) {
            svc.mainHandler.post(svc::dismissGracefully);
        } else {
            ctx.getApplicationContext().stopService(new Intent(ctx.getApplicationContext(), LiveVoiceOverlayService.class));
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sInstance = this;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        startMinimalForeground();
        attachOverlayWindows();
        startLiveSession();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        touchActivity();
        if (closing) closing = false;
        if (liveClient == null) {
            startLiveSession();
        }
        return START_NOT_STICKY;
    }

    private void startMinimalForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "Gemini Live 实时语音通话", NotificationManager.IMPORTANCE_LOW);
                ch.setSound(null, null);
                ch.enableVibration(false);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            Notification n = new Notification.Builder(this, CHANNEL_ID)
                    .setContentTitle("Gemini Live 语音通话中")
                    .setContentText("底部极光全穿透置顶 · 15秒静默自动退出")
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setOngoing(true)
                    .build();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable t) {
            Log.e(TAG, "startForeground warning: " + t.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private void attachOverlayWindows() {
        // 1. Visual-only bottom feathered mist + colorful Gemini rimmed orb (100% TOUCH-THROUGH!)
        visualView = new A3MinimalOverlayView(this);
        int visFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON;

        WindowManager.LayoutParams visLp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                dp(264),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                visFlags,
                PixelFormat.TRANSLUCENT);
        visLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        visLp.x = 0;
        visLp.y = 0;

        // 2. Two compact (+30% -> 36dp x 36dp) pure-white monochrome windows on the lower-right safe edge
        int iconSize = dp(36);
        int iconFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED;

        micView = new TinyOverlayIconView(this, TinyOverlayIconView.Kind.MIC, new TinyOverlayIconView.Callback() {
            @Override public void onTap() { toggleMute(); }
            @Override public void onVerticalDrag(int deltaY) { nudgeSideIcons(deltaY); }
        });
        micLp = new WindowManager.LayoutParams(
                iconSize, iconSize,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                iconFlags, PixelFormat.TRANSLUCENT);
        micLp.gravity = Gravity.BOTTOM | Gravity.END;
        micLp.x = dp(10);
        micLp.y = dp(130);

        closeView = new TinyOverlayIconView(this, TinyOverlayIconView.Kind.CLOSE, new TinyOverlayIconView.Callback() {
            @Override public void onTap() { dismissGracefully(); }
            @Override public void onVerticalDrag(int deltaY) { nudgeSideIcons(deltaY); }
        });
        closeLp = new WindowManager.LayoutParams(
                iconSize, iconSize,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                iconFlags, PixelFormat.TRANSLUCENT);
        closeLp.gravity = Gravity.BOTTOM | Gravity.END;
        closeLp.x = dp(10);
        closeLp.y = dp(84);

        try {
            windowManager.addView(visualView, visLp);
            windowManager.addView(micView, micLp);
            windowManager.addView(closeView, closeLp);

            visualView.setTranslationY(dp(60));
            visualView.setAlpha(0f);
            visualView.animate().translationY(0f).alpha(1f).setDuration(260)
                    .setInterpolator(new OvershootInterpolator(0.65f)).start();

            micView.setAlpha(0f);
            closeView.setAlpha(0f);
            micView.animate().alpha(1f).setDuration(240).start();
            closeView.animate().alpha(1f).setDuration(240).start();
        } catch (Throwable t) {
            Log.e(TAG, "addView overlay failed", t);
            Prefs.appendLog(this, "悬浮窗创建失败: " + t.getMessage());
            stopSelf();
        }
    }

    private void nudgeSideIcons(int deltaY) {
        if (windowManager == null || micLp == null || closeLp == null || micView == null || closeView == null) return;
        touchActivity();
        // Gravity.BOTTOM: increasing y moves UP; dragging finger down (deltaY > 0) decreases y
        int newCloseY = Math.max(dp(42), Math.min(dp(420), closeLp.y - deltaY));
        int gap = dp(46);
        closeLp.y = newCloseY;
        micLp.y = newCloseY + gap;
        try {
            windowManager.updateViewLayout(closeView, closeLp);
            windowManager.updateViewLayout(micView, micLp);
        } catch (Throwable ignored) {}
    }

    private void startLiveSession() {
        stopSessionResources();
        touchActivity();
        activeToolCount.set(0);
        userCaptionBuf.setLength(0);
        modelCaptionBuf.setLength(0);
        isMuted = false;
        pendingVoiceExit = false;
        capturingGreetingTurn = false;
        greetingCaptureBuf.reset();

        if (micView != null) micView.setMuted(false);
        if (visualView != null) {
            visualView.setState(A3MinimalOverlayView.State.CONNECTING);
            visualView.setCaption("连接中...");
        }

        // Instant local greeting check: play authentic cached Gemini "我在" in <15ms while WS connects!
        final boolean wantGreeting = Prefs.isWakeGreetingEnabled(this);
        final String chosenVoice = Prefs.getGeminiVoice(this);
        final byte[] cachedGreeting = wantGreeting ? AudioEngine.loadCachedGreetingPcm24k(this, chosenVoice) : null;
        final boolean playedLocalGreeting;

        audioEngine = new AudioEngine(this, new AudioEngine.Callback() {
            @Override
            public void onMicAudioChunk(byte[] pcm16k, float rmsLevel, boolean isSpeechLikely) {
                if (pcm16k != null && liveClient != null && liveClient.isReady()) {
                    liveClient.sendAudioChunk16k(pcm16k);
                    if (isSpeechLikely) touchActivity();
                }
                if (visualView != null && visualView.getState() == A3MinimalOverlayView.State.LISTENING) {
                    visualView.setAudioLevel(rmsLevel);
                }
            }

            @Override
            public void onOutputAudioLevel(float rmsLevel) {
                if (rmsLevel > 0.03f) touchActivity();
                if (visualView != null) visualView.setAudioLevel(rmsLevel);
            }

            @Override
            public void onPlaybackIdle() {
                mainHandler.post(() -> {
                    if (closing || visualView == null) return;
                    if (pendingVoiceExit) {
                        dismissGracefully();
                        return;
                    }
                    if (visualView.getState() == A3MinimalOverlayView.State.SPEAKING) {
                        touchActivity();
                        visualView.setState(isMuted ? A3MinimalOverlayView.State.MUTED : A3MinimalOverlayView.State.LISTENING);
                        mainHandler.removeCallbacks(clearCaptionTask);
                        mainHandler.postDelayed(clearCaptionTask, 1800L);
                    }
                });
            }

            @Override
            public void onAudioError(String error) {
                mainHandler.post(() -> {
                    if (!closing && visualView != null) {
                        visualView.setState(A3MinimalOverlayView.State.ERROR);
                        visualView.setCaption(error);
                    }
                });
            }
        });

        // Start AudioEngine immediately so local cached "我在" plays in <15ms parallel with WS handshake!
        boolean audioStarted = audioEngine.start();
        if (audioStarted && cachedGreeting != null) {
            playedLocalGreeting = audioEngine.playLocalInstantGreeting(cachedGreeting);
            if (playedLocalGreeting && visualView != null) {
                visualView.setState(A3MinimalOverlayView.State.SPEAKING);
                visualView.setCaption("我在");
            }
        } else {
            playedLocalGreeting = false;
            if (wantGreeting) {
                capturingGreetingTurn = true;
                greetingCaptureVoice = chosenVoice;
            }
        }

        liveClient = new GeminiLiveClient(this, new GeminiLiveClient.Listener() {
            @Override
            public void onConnectedReady(String activeModel, boolean isFallback) {
                mainHandler.post(() -> {
                    if (closing || visualView == null) return;
                    touchActivity();
                    if (audioEngine != null && (audioStarted || audioEngine.start())) {
                        if (!audioEngine.isPlaying()) {
                            visualView.setState(A3MinimalOverlayView.State.LISTENING);
                        }
                        if (isFallback) {
                            visualView.setCaption("已切换 " + shortModel(activeModel));
                            mainHandler.removeCallbacks(clearCaptionTask);
                            mainHandler.postDelayed(clearCaptionTask, 2200L);
                        } else if (!playedLocalGreeting) {
                            visualView.setCaption("");
                        }
                        mainHandler.removeCallbacks(idleWatchdog);
                        mainHandler.postDelayed(idleWatchdog, 1000L);
                    }
                });
            }

            @Override
            public void onModelAudio(byte[] pcm24k) {
                touchActivity();
                if (capturingGreetingTurn && pcm24k != null && greetingCaptureBuf.size() < 54000) {
                    greetingCaptureBuf.write(pcm24k, 0, Math.min(pcm24k.length, 54000 - greetingCaptureBuf.size()));
                }
                if (audioEngine != null) audioEngine.enqueueOutputPcm24k(pcm24k);
                mainHandler.post(() -> {
                    if (!closing && visualView != null && visualView.getState() != A3MinimalOverlayView.State.SPEAKING) {
                        visualView.setState(A3MinimalOverlayView.State.SPEAKING);
                    }
                });
            }

            @Override
            public void onUserTranscript(String text) {
                touchActivity();
                mainHandler.post(() -> {
                    if (closing || visualView == null) return;
                    if (showingModelCaption) {
                        userCaptionBuf.setLength(0);
                        showingModelCaption = false;
                    }
                    userCaptionBuf.append(text);
                    String fullUser = userCaptionBuf.toString();
                    visualView.setCaption(fullUser);
                    // Deterministic instant local exit (<0.3s) - never waits on LLM hesitation!
                    if (!pendingVoiceExit && isClearSelfExitUtterance(fullUser)) {
                        pendingVoiceExit = true;
                        Log.i(TAG, "Local instant self-exit triggered by transcript: " + fullUser);
                        Prefs.appendLog(LiveVoiceOverlayService.this, "本地秒退指令: " + fullUser.trim());
                        if (audioEngine != null) audioEngine.setMuted(true);
                        visualView.setCaption("再见");
                        mainHandler.postDelayed(() -> {
                            if (!closing) dismissGracefully();
                        }, 280L);
                    }
                });
            }

            @Override
            public void onModelTranscript(String text) {
                touchActivity();
                mainHandler.post(() -> {
                    if (closing || visualView == null) return;
                    if (!showingModelCaption) {
                        modelCaptionBuf.setLength(0);
                        showingModelCaption = true;
                    }
                    modelCaptionBuf.append(text);
                    visualView.setCaption(modelCaptionBuf.toString());
                });
            }

            @Override
            public void onInterrupted() {
                touchActivity();
                capturingGreetingTurn = false;
                if (audioEngine != null) audioEngine.flushPlayback();
                mainHandler.post(() -> {
                    if (!closing && visualView != null) {
                        visualView.setState(A3MinimalOverlayView.State.LISTENING);
                    }
                });
            }

            @Override
            public void onTurnComplete() {
                touchActivity();
                if (capturingGreetingTurn) {
                    capturingGreetingTurn = false;
                    byte[] captured = greetingCaptureBuf.toByteArray();
                    greetingCaptureBuf.reset();
                    if (captured.length >= 4000 && captured.length <= 54000) {
                        AudioEngine.saveCachedGreetingPcm24k(LiveVoiceOverlayService.this, greetingCaptureVoice, captured);
                    }
                }
            }

            @Override
            public void onToolStarted(String badgeText) {
                activeToolCount.incrementAndGet();
                touchActivity();
                mainHandler.post(() -> {
                    if (!closing && visualView != null) {
                        visualView.setState(A3MinimalOverlayView.State.THINKING);
                        visualView.setCaption(badgeText);
                    }
                });
            }

            @Override
            public void onToolFinished() {
                if (activeToolCount.decrementAndGet() < 0) activeToolCount.set(0);
                touchActivity();
            }

            @Override
            public void onStatusWhisper(String text) {
                touchActivity();
                mainHandler.post(() -> {
                    if (!closing && visualView != null) visualView.setCaption(text);
                });
            }

            @Override
            public void onError(String message) {
                Log.w(TAG, "Live error: " + message);
                Prefs.appendLog(LiveVoiceOverlayService.this, "Gemini Live 错误: " + message);
                mainHandler.post(() -> {
                    if (closing || visualView == null) return;
                    if (audioEngine != null) audioEngine.stop();
                    visualView.setState(A3MinimalOverlayView.State.ERROR);
                    visualView.setCaption(message);
                    touchActivity();
                    mainHandler.removeCallbacks(idleWatchdog);
                    mainHandler.postDelayed(idleWatchdog, 1000L);
                });
            }

            @Override
            public void onClosed(String reason) {
                mainHandler.post(() -> {
                    if (!closing && visualView != null) {
                        if (audioEngine != null) audioEngine.stop();
                        visualView.setState(A3MinimalOverlayView.State.ERROR);
                        visualView.setCaption("连接已断开");
                        touchActivity();
                    }
                });
            }

            @Override
            public boolean onRequestScreenCapture() {
                return captureAndSendScreenBlocking();
            }

            @Override
            public void onRequestCloseAssistant() {
                pendingVoiceExit = true;
                // Wait up to 1.4s for brief farewell ("好的") to finish, then hard-close overlay!
                mainHandler.postDelayed(() -> {
                    if (!closing) dismissGracefully();
                }, 1400L);
            }
        });

        liveClient.connect(playedLocalGreeting);
    }

    /** Deterministic local self-exit matcher (handles Traditional & Simplified Chinese!). */
    private static boolean isClearSelfExitUtterance(String raw) {
        if (raw == null) return false;
        String s = raw.replaceAll("[\\s，。！？,.!?、~～]", "")
                .replace('線', '线')
                .replace('關', '关')
                .replace('見', '见')
                .replace('閉', '闭')
                .replace('導', '导')
                .replace('寶', '宝')
                .replace('東', '东')
                .replace('點', '点')
                .replace('沒', '没');
        if (s.length() < 2 || s.length() > 12) return false;
        // Never self-exit if user is talking about another app or feature
        String[] otherTargets = {"导航", "地图", "微信", "淘宝", "拼多多", "抖音", "京东", "支付宝", "音乐", "视频", "登录", "账号", "空调", "灯", "电视"};
        for (String t : otherTargets) {
            if (s.contains(t)) return false;
        }
        String[] exitPhrases = {
                "退出", "退下", "下线", "拜拜", "再见",
                "关闭助手", "关掉助手", "关掉浮窗", "关闭浮窗",
                "不用了", "没事了", "结束通话", "先这样吧", "你可以走了"
        };
        for (String p : exitPhrases) {
            if (s.contains(p)) return true;
        }
        return false;
    }

    private boolean captureAndSendScreenBlocking() {
        if (liveClient == null || !liveClient.isReady() || visualView == null) return false;
        CountDownLatch latch = new CountDownLatch(1);
        mainHandler.post(() -> {
            setAllOverlaysVisibility(View.INVISIBLE);
            latch.countDown();
        });
        try {
            latch.await(260, TimeUnit.MILLISECONDS);
            Thread.sleep(70);
        } catch (InterruptedException ignored) {}

        byte[] jpeg = DspBridgeAccessibilityService.captureScreenJpeg();

        mainHandler.post(() -> {
            setAllOverlaysVisibility(View.VISIBLE);
            if (jpeg != null && visualView != null) visualView.triggerScanFlash();
        });
        return jpeg != null && jpeg.length > 0 && liveClient.sendScreenJpegFrame(jpeg);
    }

    private void setAllOverlaysVisibility(int vis) {
        if (visualView != null) visualView.setVisibility(vis);
        if (micView != null) micView.setVisibility(vis);
        if (closeView != null) closeView.setVisibility(vis);
    }

    private void toggleMute() {
        touchActivity();
        if (visualView != null && visualView.getState() == A3MinimalOverlayView.State.ERROR) {
            startLiveSession();
            return;
        }
        isMuted = !isMuted;
        if (audioEngine != null) audioEngine.setMuted(isMuted);
        if (isMuted && liveClient != null) liveClient.sendAudioStreamEnd();
        if (micView != null) micView.setMuted(isMuted);
        if (visualView != null) {
            visualView.setState(isMuted ? A3MinimalOverlayView.State.MUTED : A3MinimalOverlayView.State.LISTENING);
            visualView.setCaption(isMuted ? "已静音" : "");
        }
    }

    private void touchActivity() {
        lastActivityElapsedMs = SystemClock.elapsedRealtime();
    }

    private void dismissGracefully() {
        if (closing) return;
        closing = true;
        stopSessionResources();
        if (micView != null) micView.animate().alpha(0f).setDuration(150).start();
        if (closeView != null) closeView.animate().alpha(0f).setDuration(150).start();
        if (visualView != null) {
            visualView.animate()
                    .translationY(dp(60))
                    .alpha(0f)
                    .setDuration(180)
                    .setInterpolator(new DecelerateInterpolator())
                    .withEndAction(this::finishServiceCompletely)
                    .start();
        } else {
            finishServiceCompletely();
        }
    }

    private void finishServiceCompletely() {
        removeOverlayWindows();
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {}
        stopSelf();
    }

    private void stopSessionResources() {
        mainHandler.removeCallbacksAndMessages(null);
        if (audioEngine != null) {
            audioEngine.stop();
            audioEngine = null;
        }
        if (liveClient != null) {
            liveClient.close();
            liveClient = null;
        }
    }

    private void removeOverlayWindows() {
        if (visualView != null) {
            visualView.stop();
            safeRemoveView(visualView);
            visualView = null;
        }
        if (micView != null) {
            safeRemoveView(micView);
            micView = null;
        }
        if (closeView != null) {
            safeRemoveView(closeView);
            closeView = null;
        }
    }

    private void safeRemoveView(View v) {
        try {
            if (windowManager != null && v != null) {
                windowManager.removeViewImmediate(v);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public void onDestroy() {
        closing = true;
        if (sInstance == this) sInstance = null;
        stopSessionResources();
        removeOverlayWindows();
        super.onDestroy();
    }

    private static String shortModel(String full) {
        if (full == null) return "";
        return full.startsWith("models/") ? full.substring(7) : full;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
