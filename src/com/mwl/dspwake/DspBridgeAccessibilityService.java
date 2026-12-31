package com.mwl.dspwake;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.hardware.HardwareBuffer;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class DspBridgeAccessibilityService extends AccessibilityService {
    private static final String TAG = "DspWakeBridge";
    public static final String ACTION_TEST_TRIGGER = "com.mwl.dspwake.ACTION_TEST_TRIGGER";
    public static final String ACTION_SYNC_ASSIST = "com.mwl.dspwake.ACTION_SYNC_ASSIST";
    public static final String ACTION_MEMORY_OPT = "com.miui.voiceassist.action.MemoryOpt";
    private static final String KEY_XIAOAI_UI = "key_xiaoai_ui_settings";

    private static volatile DspBridgeAccessibilityService sInstance;
    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ContentObserver uiObserver;
    private ContentObserver assistObserver;
    private BroadcastReceiver eventReceiver;

    private int lastUiSetting = 8;
    private long lastTriggerElapsedMs = 0L;
    private long lastScanElapsedMs = 0L;
    private long lastHealElapsedMs = 0L;

    private volatile String pendingTarget = null;
    private volatile long pendingDeadlineMs = 0L;
    private PowerManager.WakeLock wakeLock;

    public static boolean isRunning() {
        return sInstance != null;
    }

    /** Returns the foreground app package name (ignoring our own overlay package), or "". */
    public static String getCurrentForegroundPackage() {
        DspBridgeAccessibilityService svc = sInstance;
        if (svc == null) return "";
        try {
            AccessibilityNodeInfo root = svc.getRootInActiveWindow();
            if (root != null && root.getPackageName() != null) {
                String p = root.getPackageName().toString();
                if (!svc.getPackageName().equals(p)) return p;
            }
            List<AccessibilityWindowInfo> windows = svc.getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo w : windows) {
                    if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r != null && r.getPackageName() != null) {
                        String p = r.getPackageName().toString();
                        if (!svc.getPackageName().equals(p)) return p;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    /**
     * Silky 4-step continuous in-app search macro (Taobao, Pinduoduo, JD, Douyin, etc.):
     * 1. Wait for targetPkg foreground (if provided)
     * 2. Click top search box if no EditText is open yet
     * 3. Inject keyword into focused EditText
     * 4. Click "搜索" button (or trigger IME_ENTER) to land directly on search results!
     */
    public static String runContinuousInAppSearch(String targetPkg, String keyword) {
        DspBridgeAccessibilityService svc = sInstance;
        if (svc == null || keyword == null || keyword.trim().isEmpty()) return "ERROR:无障碍服务未就绪";
        final String kw = keyword.trim();

        // Step 1: Wait until target app is in foreground (up to 3.4s)
        if (targetPkg != null && !targetPkg.isEmpty()) {
            long deadline = SystemClock.elapsedRealtime() + 3400L;
            while (SystemClock.elapsedRealtime() < deadline) {
                if (targetPkg.equals(getCurrentForegroundPackage())) {
                    break;
                }
                try { Thread.sleep(180); } catch (InterruptedException ignored) { break; }
            }
            try { Thread.sleep(380); } catch (InterruptedException ignored) {}
        }

        // Step 2: If no editable search box yet, find and click top search trigger
        if (!svc.hasVisibleEditableBlocking()) {
            boolean clickedSearchBar = false;
            for (int attempt = 0; attempt < 3 && !clickedSearchBar; attempt++) {
                clickedSearchBar = svc.clickTopSearchTriggerBlocking();
                if (!clickedSearchBar) {
                    try { Thread.sleep(320); } catch (InterruptedException ignored) {}
                }
            }
            // Wait up to 2.0s for search EditText to appear
            long editDeadline = SystemClock.elapsedRealtime() + 2000L;
            while (SystemClock.elapsedRealtime() < editDeadline) {
                if (svc.hasVisibleEditableBlocking()) break;
                try { Thread.sleep(160); } catch (InterruptedException ignored) { break; }
            }
        }

        // Step 3: Inject keyword into the search EditText
        String fillRes = inputTextToFocusedField(kw, "replace");
        if (fillRes == null || !fillRes.startsWith("OK:")) {
            return fillRes != null ? fillRes : "ERROR:未找到搜索输入框";
        }

        // Step 4: Auto-click "搜索" submit button (or send IME_ENTER)
        try { Thread.sleep(220); } catch (InterruptedException ignored) {}
        boolean submitted = svc.submitSearchActionBlocking();
        Log.i(TAG, "runContinuousInAppSearch pkg=" + targetPkg + " kw=" + kw + " submitted=" + submitted);
        return (submitted ? "SEARCHED:" : "FILLED:") + kw;
    }

    private boolean hasVisibleEditableBlocking() {
        AtomicReference<Boolean> ref = new AtomicReference<>(false);
        CountDownLatch latch = new CountDownLatch(1);
        handler.post(() -> {
            try {
                ref.set(findEditableInputNode() != null);
            } catch (Throwable ignored) {
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(800, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        return Boolean.TRUE.equals(ref.get());
    }

    private boolean clickTopSearchTriggerBlocking() {
        AtomicReference<Boolean> ref = new AtomicReference<>(false);
        CountDownLatch latch = new CountDownLatch(1);
        handler.post(() -> {
            try {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root != null) {
                    int screenH = getResources().getDisplayMetrics().heightPixels;
                    AccessibilityNodeInfo hit = findTopSearchBarNode(root, screenH);
                    if (hit != null) {
                        AccessibilityNodeInfo clickable = findClickableSelfOrParent(hit);
                        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            ref.set(true);
                        } else if (hit.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            ref.set(true);
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(1000, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        return Boolean.TRUE.equals(ref.get());
    }

    private boolean submitSearchActionBlocking() {
        AtomicReference<Boolean> ref = new AtomicReference<>(false);
        CountDownLatch latch = new CountDownLatch(1);
        handler.post(() -> {
            try {
                AccessibilityNodeInfo root = getRootInActiveWindow();
                if (root != null) {
                    int screenH = getResources().getDisplayMetrics().heightPixels;
                    AccessibilityNodeInfo btn = findSearchSubmitButton(root, screenH);
                    if (btn != null) {
                        AccessibilityNodeInfo clickable = findClickableSelfOrParent(btn);
                        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                            ref.set(true);
                            return;
                        }
                    }
                }
                AccessibilityNodeInfo edit = findEditableInputNode();
                if (edit != null && Build.VERSION.SDK_INT >= 30) {
                    if (edit.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) {
                        ref.set(true);
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                latch.countDown();
            }
        });
        try { latch.await(1000, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        return Boolean.TRUE.equals(ref.get());
    }

    private AccessibilityNodeInfo findTopSearchBarNode(AccessibilityNodeInfo root, int screenH) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        AccessibilityNodeInfo bestIdMatch = null;
        AccessibilityNodeInfo bestTextMatch = null;
        android.graphics.Rect r = new android.graphics.Rect();
        int topBand = (int) (screenH * 0.34f);

        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isVisibleToUser()) {
                n.getBoundsInScreen(r);
                if (r.width() > 20 && r.height() > 20 && r.top >= 0 && r.top < topBand) {
                    String id = n.getViewIdResourceName() != null ? n.getViewIdResourceName().toLowerCase() : "";
                    String ts = n.getText() != null ? n.getText().toString().trim() : "";
                    String ds = n.getContentDescription() != null ? n.getContentDescription().toString().trim() : "";
                    if ((id.contains("search") && !id.contains("voice") && !id.contains("scan") && !id.contains("camera") && !id.contains("photo"))) {
                        if (bestIdMatch == null || r.width() > 220) {
                            bestIdMatch = n;
                        }
                    }
                    if (ts.contains("搜索") || ds.contains("搜索") || ts.contains("搜一搜") || ds.contains("搜一搜")
                            || ts.contains("大家都在搜") || ds.contains("搜索栏")) {
                        if (bestTextMatch == null) bestTextMatch = n;
                    }
                }
            }
            int c = n.getChildCount();
            for (int i = 0; i < c; i++) {
                AccessibilityNodeInfo child = n.getChild(i);
                if (child != null) q.add(child);
            }
        }
        return bestIdMatch != null ? bestIdMatch : bestTextMatch;
    }

    private AccessibilityNodeInfo findSearchSubmitButton(AccessibilityNodeInfo root, int screenH) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        AccessibilityNodeInfo best = null;
        int bestRight = -1;
        android.graphics.Rect r = new android.graphics.Rect();
        int topBand = (int) (screenH * 0.30f);

        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (n.isVisibleToUser() && !n.isEditable()) {
                n.getBoundsInScreen(r);
                if (r.top >= 0 && r.top < topBand && r.width() > 20) {
                    String ts = n.getText() != null ? n.getText().toString().trim() : "";
                    String ds = n.getContentDescription() != null ? n.getContentDescription().toString().trim() : "";
                    if ("搜索".equals(ts) || "搜索".equals(ds) || "找商品".equals(ts) || "搜一下".equals(ts)) {
                        if (r.right > bestRight) {
                            bestRight = r.right;
                            best = n;
                        }
                    }
                }
            }
            int c = n.getChildCount();
            for (int i = 0; i < c; i++) {
                AccessibilityNodeInfo child = n.getChild(i);
                if (child != null) q.add(child);
            }
        }
        return best;
    }

    /**
     * Writes, appends, or clears text in the currently focused input box (e.g., WeChat, Notes,
     * Browser) via official AccessibilityService ACTION_SET_TEXT (with clipboard paste fallback).
     * Never clicks Send automatically.
     */
    public static String inputTextToFocusedField(String text, String mode) {
        DspBridgeAccessibilityService svc = sInstance;
        if (svc == null) {
            return "ERROR:无障碍服务未运行";
        }
        String cleanMode = mode != null ? mode.trim().toLowerCase() : "append";
        AtomicReference<String> resRef = new AtomicReference<>("ERROR:未找到可输入文本框");
        CountDownLatch latch = new CountDownLatch(1);

        svc.handler.post(() -> {
            try {
                AccessibilityNodeInfo target = svc.findEditableInputNode();
                if (target == null) {
                    if (!"clear".equals(cleanMode) && text != null && !text.trim().isEmpty()) {
                        ClipboardManager cm = (ClipboardManager) svc.getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(ClipData.newPlainText("gemini_voice", text.trim()));
                            resRef.set("CLIPBOARD:" + text.trim());
                            return;
                        }
                    }
                    resRef.set("ERROR:当前页面没有找到输入框，请先点开输入栏");
                    return;
                }
                if (!target.isFocused()) {
                    target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                    target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                }

                String existing = "";
                CharSequence curCs = target.getText();
                if (curCs != null && !target.isShowingHintText()) {
                    existing = curCs.toString();
                }

                String finalText;
                if ("clear".equals(cleanMode)) {
                    finalText = "";
                } else if ("replace".equals(cleanMode)) {
                    finalText = text != null ? text : "";
                } else {
                    String add = text != null ? text : "";
                    finalText = existing.isEmpty() ? add : (existing + add);
                }

                Bundle args = new Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText);
                boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);

                if (!ok && !"clear".equals(cleanMode) && text != null && !text.isEmpty()) {
                    ClipboardManager cm = (ClipboardManager) svc.getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("gemini_voice", text));
                        ok = target.performAction(AccessibilityNodeInfo.ACTION_PASTE);
                        if (!ok) {
                            resRef.set("CLIPBOARD:" + text);
                            return;
                        }
                    }
                }

                if (ok) {
                    resRef.set("OK:" + finalText);
                } else {
                    resRef.set("ERROR:输入框不支持自动清空或写入");
                }
            } catch (Throwable t) {
                resRef.set("ERROR:" + t.getMessage());
            } finally {
                latch.countDown();
            }
        });

        try {
            latch.await(2000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {}
        return resRef.get();
    }

    private AccessibilityNodeInfo findEditableInputNode() {
        try {
            AccessibilityNodeInfo focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focused != null && focused.isEditable()) {
                return focused;
            }
        } catch (Throwable ignored) {}

        AccessibilityNodeInfo active = getRootInActiveWindow();
        AccessibilityNodeInfo found = findBestEditableInTree(active);
        if (found != null) return found;

        List<AccessibilityWindowInfo> windows = getWindows();
        if (windows != null) {
            for (AccessibilityWindowInfo w : windows) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && r.getPackageName() != null
                        && getPackageName().equals(r.getPackageName().toString())) {
                    continue;
                }
                found = findBestEditableInTree(r);
                if (found != null) return found;
            }
        }
        return null;
    }

    private AccessibilityNodeInfo findBestEditableInTree(AccessibilityNodeInfo root) {
        if (root == null) return null;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        AccessibilityNodeInfo fallback = null;
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            CharSequence cls = n.getClassName();
            boolean looksEditable = n.isEditable()
                    || (cls != null && cls.toString().contains("EditText"));
            if (looksEditable && n.isVisibleToUser()) {
                if (n.isFocused()) return n;
                fallback = n;
            }
            int c = n.getChildCount();
            for (int i = 0; i < c; i++) {
                AccessibilityNodeInfo child = n.getChild(i);
                if (child != null) q.add(child);
            }
        }
        return fallback;
    }

    /**
     * Captures a single downscaled JPEG screenshot (<46 KiB) on demand via official
     * AccessibilityService.takeScreenshot() (no MediaProjection confirmation dialog).
     */
    public static byte[] captureScreenJpeg() {
        DspBridgeAccessibilityService svc = sInstance;
        if (svc == null) {
            Log.w(TAG, "captureScreenJpeg: accessibility service not running");
            return null;
        }
        AtomicReference<byte[]> ref = new AtomicReference<>(null);
        CountDownLatch latch = new CountDownLatch(1);
        try {
            svc.takeScreenshot(Display.DEFAULT_DISPLAY, svc.getMainExecutor(),
                    new AccessibilityService.TakeScreenshotCallback() {
                        @Override
                        public void onSuccess(AccessibilityService.ScreenshotResult result) {
                            HardwareBuffer hb = null;
                            Bitmap hwBmp = null;
                            Bitmap softBmp = null;
                            Bitmap scaled = null;
                            try {
                                hb = result.getHardwareBuffer();
                                hwBmp = Bitmap.wrapHardwareBuffer(hb, result.getColorSpace());
                                if (hwBmp != null) {
                                    softBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false);
                                }
                                if (softBmp != null) {
                                    int w = softBmp.getWidth();
                                    int h = softBmp.getHeight();
                                    int maxSide = 720;
                                    Bitmap target = softBmp;
                                    if (w > maxSide || h > maxSide) {
                                        float scale = (float) maxSide / Math.max(w, h);
                                        int nw = Math.max(1, Math.round(w * scale));
                                        int nh = Math.max(1, Math.round(h * scale));
                                        scaled = Bitmap.createScaledBitmap(softBmp, nw, nh, true);
                                        target = scaled;
                                    }
                                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                                    target.compress(Bitmap.CompressFormat.JPEG, 70, baos);
                                    if (baos.size() > 46000) {
                                        baos.reset();
                                        target.compress(Bitmap.CompressFormat.JPEG, 50, baos);
                                    }
                                    ref.set(baos.toByteArray());
                                    Log.i(TAG, "captureScreenJpeg ok: " + baos.size() + " bytes");
                                }
                            } catch (Throwable t) {
                                Log.e(TAG, "captureScreenJpeg encode failed", t);
                            } finally {
                                if (scaled != null && !scaled.isRecycled()) scaled.recycle();
                                if (softBmp != null && !softBmp.isRecycled()) softBmp.recycle();
                                if (hwBmp != null && !hwBmp.isRecycled()) hwBmp.recycle();
                                if (hb != null) {
                                    try { hb.close(); } catch (Throwable ignored) {}
                                }
                                latch.countDown();
                            }
                        }

                        @Override
                        public void onFailure(int errorCode) {
                            Log.w(TAG, "takeScreenshot failed errorCode=" + errorCode);
                            latch.countDown();
                        }
                    });
            latch.await(2500, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Log.e(TAG, "captureScreenJpeg exception", t);
        }
        return ref.get();
    }

    public static void triggerManualTest(Context ctx) {
        DspBridgeAccessibilityService svc = sInstance;
        if (svc != null) {
            svc.handler.post(() -> svc.triggerDirectLaunch("manual_ui_test"));
        } else {
            Prefs.appendLog(ctx, "Manual test failed: accessibility service not running");
        }
    }

    public static void launchAfterUnlock(Context ctx, String target) {
        DspBridgeAccessibilityService svc = sInstance;
        if (svc != null) {
            svc.handler.post(() -> svc.launchTargetInternal(target != null ? target : svc.resolveTarget()));
        } else {
            Prefs.appendLog(ctx, "Unlock callback: service null, fallback direct launch");
            String t = target != null ? target : Prefs.MODE_CHATGPT;
            startTargetActivity(ctx, t);
        }
    }

    public static boolean hasWriteSecureSettings(Context ctx) {
        try {
            return ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static void schedulePostBootHeal(Context ctx, String reason) {
        final Context appCtx = ctx.getApplicationContext();
        long[] delays = {500L, 2500L, 6500L, 14000L, 25000L};
        for (long d : delays) {
            sMainHandler.postDelayed(() -> syncAssistantVoiceInteraction(appCtx, reason + "+" + d + "ms"), d);
        }
    }

    public static boolean syncAssistantVoiceInteraction(Context ctx, String reason) {
        if (!Prefs.isGuardPowerAssist(ctx)) {
            return false;
        }
        if (!hasWriteSecureSettings(ctx)) {
            Log.w(TAG, "syncAssistant skipped (no WRITE_SECURE_SETTINGS) reason=" + reason);
            return false;
        }
        try {
            UserManager um = (UserManager) ctx.getSystemService(USER_SERVICE);
            if (um != null && !um.isUserUnlocked()) {
                Log.i(TAG, "syncAssistant deferred (user locked) reason=" + reason);
                return false;
            }
        } catch (Throwable ignored) {}

        try {
            String assistant = Settings.Secure.getString(ctx.getContentResolver(), "assistant");
            String vis = Settings.Secure.getString(ctx.getContentResolver(), "voice_interaction_service");

            boolean changed = false;
            if (assistant != null && assistant.contains("/") && !assistant.startsWith("com.miui.voiceassist/")) {
                if (vis == null || vis.isEmpty() || !assistant.equals(vis)) {
                    ComponentName cn = ComponentName.unflattenFromString(assistant);
                    if (cn != null) {
                        Intent check = new Intent("android.service.voice.VoiceInteractionService");
                        check.setComponent(cn);
                        ResolveInfo ri = ctx.getPackageManager().resolveService(check, 0);
                        if (ri != null) {
                            Settings.Secure.putString(ctx.getContentResolver(), "voice_interaction_service", assistant);
                            changed = true;
                            Prefs.appendLog(ctx, "自动修复电源键助理 [" + reason + "] -> " + cn.getPackageName());
                            Log.i(TAG, "Auto-healed voice_interaction_service [" + reason + "] " + vis + " -> " + assistant);
                        } else {
                            Log.w(TAG, "Assistant service not yet resolvable: " + assistant);
                        }
                    }
                }
            }

            int pblp = Settings.Global.getInt(ctx.getContentResolver(), "power_button_long_press", 0);
            if (pblp != 0) {
                Settings.Global.putInt(ctx.getContentResolver(), "power_button_long_press", 0);
                changed = true;
                Prefs.appendLog(ctx, "自动恢复 power_button_long_press=0 [" + reason + "]");
                Log.i(TAG, "Auto-healed power_button_long_press -> 0");
            }
            return changed;
        } catch (Throwable t) {
            Log.e(TAG, "syncAssistantVoiceInteraction failed", t);
            Prefs.appendLog(ctx, "电源键助理修复失败: " + t.getMessage());
            return false;
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        lastUiSetting = readXiaoAiUiSetting();

        uiObserver = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                onXiaoAiUiSettingChanged();
            }
        };
        try {
            getContentResolver().registerContentObserver(
                    Settings.Global.getUriFor(KEY_XIAOAI_UI), false, uiObserver);
        } catch (Throwable t) {
            Log.e(TAG, "registerContentObserver failed", t);
        }

        assistObserver = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastHealElapsedMs < 800L) return;
                lastHealElapsedMs = now;
                handler.postDelayed(() -> syncAssistantVoiceInteraction(
                        DspBridgeAccessibilityService.this, "vis_observer"), 350L);
            }
        };
        try {
            getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor("voice_interaction_service"), false, assistObserver);
            getContentResolver().registerContentObserver(
                    Settings.Secure.getUriFor("assistant"), false, assistObserver);
        } catch (Throwable t) {
            Log.e(TAG, "register assistObserver failed", t);
        }

        eventReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                String act = intent.getAction();
                if (ACTION_TEST_TRIGGER.equals(act)) {
                    String forced = intent.getStringExtra("target");
                    if (forced != null && !forced.isEmpty()) {
                        launchTargetInternal(forced);
                    } else {
                        triggerDirectLaunch("adb_test_broadcast");
                    }
                } else if (ACTION_SYNC_ASSIST.equals(act) || Intent.ACTION_USER_UNLOCKED.equals(act)) {
                    schedulePostBootHeal(DspBridgeAccessibilityService.this, "receiver_" + act);
                } else if (ACTION_MEMORY_OPT.equals(act)) {
                    int cur = readXiaoAiUiSetting();
                    Log.i(TAG, "Received MemoryOpt broadcast, uiSetting=" + cur);
                    if (cur == 0) {
                        onXiaoAiDetected("broadcast_memory_opt");
                    }
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_TEST_TRIGGER);
        filter.addAction(ACTION_SYNC_ASSIST);
        filter.addAction(Intent.ACTION_USER_UNLOCKED);
        filter.addAction(ACTION_MEMORY_OPT);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(eventReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(eventReceiver, filter);
        }

        // Immediately check and schedule staggered post-boot heal for voice_interaction_service
        schedulePostBootHeal(this, "service_connected");

        Prefs.appendLog(this, "ServiceConnected (uiSetting=" + lastUiSetting
                + ", guardPerm=" + hasWriteSecureSettings(this)
                + ", assistant=" + readDefaultAssistantRaw() + ")");
        Log.i(TAG, "onServiceConnected uiSetting=" + lastUiSetting);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (sInstance == this) {
            sInstance = null;
        }
        try {
            if (uiObserver != null) getContentResolver().unregisterContentObserver(uiObserver);
        } catch (Throwable ignored) {}
        try {
            if (assistObserver != null) getContentResolver().unregisterContentObserver(assistObserver);
        } catch (Throwable ignored) {}
        try {
            if (eventReceiver != null) unregisterReceiver(eventReceiver);
        } catch (Throwable ignored) {}
        releaseWakeLock();
        Prefs.appendLog(this, "ServiceDestroyed");
    }

    @Override
    public void onInterrupt() {
        Log.w(TAG, "onInterrupt");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        CharSequence pkgCs = event.getPackageName();
        String pkg = pkgCs != null ? pkgCs.toString() : "";

        // Ultra-fast early exit (0.00% idle CPU when packageNames filter is open for voice typing)
        if (pendingTarget == null && !"com.miui.voiceassist".equals(pkg)) {
            return;
        }

        int type = event.getEventType();

        // 1. Backup trigger if XiaoAI float window appears and ContentObserver hasn't fired yet
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && "com.miui.voiceassist".equals(pkg)) {
            CharSequence clsCs = event.getClassName();
            String cls = clsCs != null ? clsCs.toString() : "";
            if (!isXiaoAiSettingsOrEnrollment(cls) && readXiaoAiUiSetting() == 0) {
                onXiaoAiDetected("a11y_window:" + cls);
            }
        }

        // 2. If we are waiting to click QuickTile or Voice / Gemini Live button, inspect window
        if (pendingTarget != null) {
            long now = SystemClock.elapsedRealtime();
            if (now > pendingDeadlineMs) {
                onPendingExpired(pendingTarget);
                return;
            }
            long minInterval = Prefs.MODE_CHATGPT_OVERLAY.equals(pendingTarget) ? 80L : 160L;
            if (now - lastScanElapsedMs >= minInterval) {
                lastScanElapsedMs = now;
                if (Prefs.MODE_CHATGPT_OVERLAY.equals(pendingTarget)) {
                    tryClickChatGptQuickTile();
                } else {
                    tryClickVoiceButton();
                }
            }
        }
    }

    private boolean isXiaoAiSettingsOrEnrollment(String cls) {
        if (cls == null) return false;
        return cls.contains("Setting")
                || cls.contains("Training")
                || cls.contains("Udk")
                || cls.contains("MainActivity")
                || cls.contains("TabHost")
                || cls.contains("Guide");
    }

    private int readXiaoAiUiSetting() {
        try {
            return Settings.Global.getInt(getContentResolver(), KEY_XIAOAI_UI, 8);
        } catch (Throwable t) {
            return 8;
        }
    }

    private String readDefaultAssistantRaw() {
        try {
            String a = Settings.Secure.getString(getContentResolver(), "assistant");
            if (a != null && !a.isEmpty()) return a;
            String v = Settings.Secure.getString(getContentResolver(), "voice_interaction_service");
            return v != null ? v : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private void onXiaoAiUiSettingChanged() {
        int cur = readXiaoAiUiSetting();
        int prev = lastUiSetting;
        lastUiSetting = cur;
        Log.i(TAG, "key_xiaoai_ui_settings changed: " + prev + " -> " + cur);
        if (cur == 0 && prev != 0) {
            onXiaoAiDetected("global_ui_8to0");
        }
    }

    private void onXiaoAiDetected(String source) {
        if (!Prefs.isEnabled(this)) {
            Log.i(TAG, "Bridge disabled, ignoring " + source);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastTriggerElapsedMs < 2500L) {
            Log.i(TAG, "Debounced duplicate trigger: " + source);
            return;
        }

        // Do not hijack when user is actively in VoiceTrigger enrollment / settings UI
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            CharSequence rp = root.getPackageName();
            if (rp != null && "com.miui.voicetrigger".equals(rp.toString())) {
                Log.i(TAG, "Ignoring trigger while in VoiceTrigger UI");
                return;
            }
        }

        lastTriggerElapsedMs = now;
        final String target = resolveTarget();
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        boolean locked = km != null && km.isKeyguardLocked();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean interactive = pm != null && pm.isInteractive();

        Prefs.appendLog(this, "DSP WAKE [" + source + "] locked=" + locked
                + " screenOn=" + interactive + " -> " + target);
        Log.i(TAG, "Handling DSP wake source=" + source + " target=" + target + " locked=" + locked);

        // Keep XiaoAI's dedicated STREAM_ASSISTANT (11) muted on current route (incl. Bluetooth)
        // without ever touching STREAM_MUSIC, STREAM_RING, or STREAM_VOICE_CALL.
        ensureXiaoAiStreamSilent();

        acquireBriefWakeLock();

        // Step 1: Dismiss XiaoAI immediately so it releases the microphone
        performGlobalAction(GLOBAL_ACTION_BACK);

        // Step 2: Confirm dismissal at +110ms
        handler.postDelayed(() -> {
            if (readXiaoAiUiSetting() == 0) {
                performGlobalAction(GLOBAL_ACTION_BACK);
            }
        }, 110L);

        // Step 3: Parallel speedup! For Gemini Live overlay, launch at +90ms so TLS/WebSocket connects
        // immediately while XiaoAI finishes dismissing (saves ~150-200ms on every wake!).
        int delay = Prefs.MODE_GEMINI_LIVE_OVERLAY.equals(target) ? 90 : Prefs.getDismissDelayMs(this);
        handler.postDelayed(() -> dispatchToTarget(target), delay);
    }

    private void ensureXiaoAiStreamSilent() {
        try {
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            if (am != null) {
                final int streamAssistant = 11; // Android/MIUI STREAM_ASSISTANT
                int cur = am.getStreamVolume(streamAssistant);
                if (cur > 0) {
                    am.setStreamVolume(streamAssistant, 0, 0);
                    Log.i(TAG, "Muted STREAM_ASSISTANT (11) from " + cur + " -> 0");
                }
            }
        } catch (Throwable ignored) {}
    }

    private void triggerDirectLaunch(String source) {
        String target = resolveTarget();
        Prefs.appendLog(this, "DIRECT TEST [" + source + "] -> " + target);
        acquireBriefWakeLock();
        dispatchToTarget(target);
    }

    private void dispatchToTarget(String target) {
        if (Prefs.MODE_GEMINI_LIVE_OVERLAY.equals(target)) {
            // LiveVoiceOverlayActivity supports showWhenLocked + turnScreenOn natively
            launchTargetInternal(target);
            return;
        }
        KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        boolean locked = km != null && km.isKeyguardLocked();
        if (locked) {
            Intent tramp = new Intent(this, WakeTrampolineActivity.class);
            tramp.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            tramp.putExtra(WakeTrampolineActivity.EXTRA_TARGET, target);
            try {
                startActivity(tramp);
            } catch (Throwable t) {
                Prefs.appendLog(this, "Trampoline start failed: " + t.getMessage());
                launchTargetInternal(target);
            }
        } else {
            launchTargetInternal(target);
        }
    }

    private void launchTargetInternal(String target) {
        if (Prefs.MODE_GEMINI_LIVE_OVERLAY.equals(target)) {
            pendingTarget = null;
            try {
                boolean hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
                boolean hasOverlay = Settings.canDrawOverlays(this);
                if (hasMic && hasOverlay) {
                    LiveVoiceOverlayService.startOverlay(this);
                    Prefs.appendLog(this, "Started A3 Always-On-Top Gemini Live Overlay");
                } else {
                    Intent perm = new Intent(this, LiveVoiceOverlayActivity.class);
                    perm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    startActivity(perm);
                }
            } catch (Throwable t) {
                Log.e(TAG, "Launch LiveVoiceOverlayService failed", t);
                Prefs.appendLog(this, "Launch Gemini Live failed: " + t.getMessage());
            }
            return;
        }
        if (Prefs.MODE_CHATGPT_OVERLAY.equals(target)) {
            launchChatGptOverlayViaQuickTile();
            return;
        }
        pendingTarget = target;
        pendingDeadlineMs = SystemClock.elapsedRealtime() + 7000L;
        lastScanElapsedMs = 0L;

        startTargetActivity(this, target);

        // Schedule proactive polling checks ONLY for the next 5s (zero background polling when idle)
        long[] delays = {350L, 650L, 1000L, 1450L, 2000L, 2700L, 3500L, 4500L};
        for (long d : delays) {
            handler.postDelayed(() -> {
                if (pendingTarget != null && !Prefs.MODE_CHATGPT_OVERLAY.equals(pendingTarget)
                        && SystemClock.elapsedRealtime() <= pendingDeadlineMs) {
                    tryClickVoiceButton();
                }
            }, d);
        }
    }

    private void launchChatGptOverlayViaQuickTile() {
        pendingTarget = Prefs.MODE_CHATGPT_OVERLAY;
        pendingDeadlineMs = SystemClock.elapsedRealtime() + 2400L;
        lastScanElapsedMs = 0L;

        boolean expanded = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS);
        Prefs.appendLog(this, "ChatGPT overlay: expand QS ok=" + expanded);
        Log.i(TAG, "ChatGPT overlay: expand QS ok=" + expanded);

        long[] delays = {140L, 280L, 460L, 700L, 1000L, 1400L, 1850L};
        for (long d : delays) {
            handler.postDelayed(() -> {
                if (Prefs.MODE_CHATGPT_OVERLAY.equals(pendingTarget)) {
                    if (SystemClock.elapsedRealtime() <= pendingDeadlineMs) {
                        tryClickChatGptQuickTile();
                    } else {
                        onPendingExpired(Prefs.MODE_CHATGPT_OVERLAY);
                    }
                }
            }, d);
        }
        handler.postDelayed(() -> {
            if (Prefs.MODE_CHATGPT_OVERLAY.equals(pendingTarget)) {
                onPendingExpired(Prefs.MODE_CHATGPT_OVERLAY);
            }
        }, 2500L);
    }

    private void onPendingExpired(String expiredTarget) {
        pendingTarget = null;
        if (Prefs.MODE_CHATGPT_OVERLAY.equals(expiredTarget)) {
            Prefs.appendLog(this, "未在控制中心找到 ChatGPT 快捷开关，自动回退普通语音模式");
            Log.w(TAG, "ChatGPT QuickTile not found in Control Center, falling back to app voice");
            performGlobalAction(GLOBAL_ACTION_BACK);
            handler.postDelayed(() -> launchTargetInternal(Prefs.MODE_CHATGPT), 260L);
        } else {
            Prefs.appendLog(this, "Pending click expired for " + expiredTarget);
        }
    }

    private void tryClickChatGptQuickTile() {
        if (!Prefs.MODE_CHATGPT_OVERLAY.equals(pendingTarget)) return;

        AccessibilityNodeInfo sysuiRoot = findWindowRootForPackage("com.android.systemui");
        if (sysuiRoot == null) {
            return;
        }
        AccessibilityNodeInfo tileLabel = findExactLabelNode(sysuiRoot, "ChatGPT");
        if (tileLabel == null) {
            return;
        }
        AccessibilityNodeInfo clickable = findClickableSelfOrParent(tileLabel);
        if (clickable != null) {
            boolean ok = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            Prefs.appendLog(this, "Clicked Control Center [ChatGPT] tile ok=" + ok);
            Log.i(TAG, "Clicked Control Center ChatGPT tile ok=" + ok);
            if (ok) {
                pendingTarget = null;
            }
        }
    }

    private AccessibilityNodeInfo findExactLabelNode(AccessibilityNodeInfo root, String exactLabel) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            CharSequence d = n.getContentDescription();
            CharSequence t = n.getText();
            if ((d != null && d.toString().trim().equalsIgnoreCase(exactLabel))
                    || (t != null && t.toString().trim().equalsIgnoreCase(exactLabel))) {
                return n;
            }
            int count = n.getChildCount();
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) q.add(c);
            }
        }
        return null;
    }

    private static void startTargetActivity(Context ctx, String target) {
        try {
            Intent intent;
            if (Prefs.MODE_CHATGPT.equals(target)) {
                intent = new Intent(Intent.ACTION_VIEW, Uri.parse("https://chat.com/c?mode=voice"));
                intent.setPackage("com.openai.chatgpt");
                intent.putExtra("com.openai.feature.shortcut.impl.ShortcutInitializer.EXTRA_SHORTCUT", "launcher_shortcut");
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                if (intent.resolveActivity(ctx.getPackageManager()) == null) {
                    intent = ctx.getPackageManager().getLaunchIntentForPackage("com.openai.chatgpt");
                    if (intent != null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
            } else if (Prefs.MODE_GEMINI_LIVE.equals(target) || Prefs.MODE_GEMINI_MIC.equals(target)) {
                intent = new Intent();
                intent.setClassName("com.google.android.apps.bard",
                        "com.google.android.apps.bard.shellapp.BardEntryPointActivity");
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                if (intent.resolveActivity(ctx.getPackageManager()) == null) {
                    intent = new Intent(Intent.ACTION_ASSIST);
                    intent.setPackage("com.google.android.googlequicksearchbox");
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
            } else if (target != null && target.startsWith("pkg:")) {
                String pkg = target.substring(4);
                intent = new Intent(Intent.ACTION_ASSIST);
                intent.setPackage(pkg);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            } else {
                intent = new Intent(Intent.ACTION_ASSIST);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            if (intent != null) {
                ctx.startActivity(intent);
            }
        } catch (Throwable t) {
            Log.e(TAG, "startTargetActivity failed for " + target, t);
            Prefs.appendLog(ctx, "Launch error (" + target + "): " + t.getMessage());
        }
    }

    private String resolveTarget() {
        String mode = Prefs.getTargetMode(this);
        if (!Prefs.MODE_AUTO.equals(mode)) {
            return mode;
        }
        String raw = readDefaultAssistantRaw();
        if (raw.contains("com.openai.chatgpt")) {
            return Prefs.MODE_CHATGPT;
        }
        if (raw.contains("com.google.android.googlequicksearchbox") || raw.contains("com.google.android.apps.bard")) {
            return Prefs.MODE_GEMINI_LIVE;
        }
        int slash = raw.indexOf('/');
        if (slash > 0) {
            return "pkg:" + raw.substring(0, slash);
        }
        return Prefs.MODE_CHATGPT;
    }

    private void tryClickVoiceButton() {
        String target = pendingTarget;
        if (target == null) return;

        String expectedPkg;
        String[] clickTargets;
        String[] alreadyActiveMarkers;

        if (Prefs.MODE_CHATGPT.equals(target)) {
            expectedPkg = "com.openai.chatgpt";
            clickTargets = new String[] {
                    "开始语音对话", "Start voice mode", "Start voice conversation", "Voice mode", "语音模式"
            };
            alreadyActiveMarkers = new String[] {
                    "结束语音", "关闭语音", "停止语音", "End voice", "End conversation", "Mute microphone", "静音"
            };
        } else if (Prefs.MODE_GEMINI_LIVE.equals(target)) {
            expectedPkg = "com.google.android.googlequicksearchbox";
            clickTargets = new String[] {
                    "打开 Gemini Live", "开启 Gemini Live", "Open Gemini Live", "Start Gemini Live", "Gemini Live"
            };
            alreadyActiveMarkers = new String[] {
                    "结束 Live", "关闭 Live", "暂停 Live", "End Live", "Close Live"
            };
        } else if (Prefs.MODE_GEMINI_MIC.equals(target)) {
            expectedPkg = "com.google.android.googlequicksearchbox";
            clickTargets = new String[] {
                    "麦克风", "Microphone", "使用语音输入"
            };
            alreadyActiveMarkers = new String[] {
                    "正在聆听", "Listening"
            };
        } else {
            pendingTarget = null;
            return;
        }

        AccessibilityNodeInfo targetRoot = findWindowRootForPackage(expectedPkg);
        if (targetRoot == null) {
            return;
        }

        // First check if voice session is already active (avoid toggling it off)
        if (containsAnyLabel(targetRoot, alreadyActiveMarkers)) {
            Prefs.appendLog(this, "Already in voice session (" + target + ")");
            pendingTarget = null;
            return;
        }

        AccessibilityNodeInfo btn = findNodeByLabels(targetRoot, clickTargets);
        if (btn != null) {
            AccessibilityNodeInfo clickable = findClickableSelfOrParent(btn);
            if (clickable != null) {
                boolean ok = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                CharSequence desc = btn.getContentDescription();
                CharSequence txt = btn.getText();
                Prefs.appendLog(this, "Clicked [" + (desc != null ? desc : txt) + "] ok=" + ok);
                Log.i(TAG, "Clicked voice button ok=" + ok + " target=" + target);
                if (ok) {
                    pendingTarget = null;
                }
            }
        }
    }

    private AccessibilityNodeInfo findWindowRootForPackage(String pkg) {
        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active != null && active.getPackageName() != null
                && pkg.equals(active.getPackageName().toString())) {
            return active;
        }
        List<AccessibilityWindowInfo> windows = getWindows();
        if (windows != null) {
            for (AccessibilityWindowInfo w : windows) {
                AccessibilityNodeInfo r = w.getRoot();
                if (r != null && r.getPackageName() != null
                        && pkg.equals(r.getPackageName().toString())) {
                    return r;
                }
            }
        }
        return null;
    }

    private boolean containsAnyLabel(AccessibilityNodeInfo root, String[] markers) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (matchesAny(n.getContentDescription(), markers) || matchesAny(n.getText(), markers)) {
                return true;
            }
            int count = n.getChildCount();
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) q.add(c);
            }
        }
        return false;
    }

    private AccessibilityNodeInfo findNodeByLabels(AccessibilityNodeInfo root, String[] labels) {
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        while (!q.isEmpty()) {
            AccessibilityNodeInfo n = q.poll();
            if (n == null) continue;
            if (matchesAny(n.getContentDescription(), labels) || matchesAny(n.getText(), labels)) {
                return n;
            }
            int count = n.getChildCount();
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) q.add(c);
            }
        }
        return null;
    }

    private boolean matchesAny(CharSequence cs, String[] labels) {
        if (cs == null) return false;
        String s = cs.toString().trim();
        if (s.isEmpty()) return false;
        for (String l : labels) {
            if (s.equalsIgnoreCase(l) || s.contains(l)) {
                return true;
            }
        }
        return false;
    }

    private AccessibilityNodeInfo findClickableSelfOrParent(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo cur = node;
        int depth = 0;
        while (cur != null && depth < 5) {
            if (cur.isClickable()) return cur;
            cur = cur.getParent();
            depth++;
        }
        return node;
    }

    @SuppressWarnings("deprecation")
    private void acquireBriefWakeLock() {
        try {
            releaseWakeLock();
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                | PowerManager.ON_AFTER_RELEASE,
                        "DspWakeBridge:WakeHandoff");
                wakeLock.acquire(8000L);
            }
        } catch (Throwable t) {
            Log.w(TAG, "acquireBriefWakeLock failed", t);
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {}
    }
}
