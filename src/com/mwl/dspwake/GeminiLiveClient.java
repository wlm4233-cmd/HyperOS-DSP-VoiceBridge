package com.mwl.dspwake;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Gemini Live v1beta BidiGenerateContent client (v2.4.0):
 * - Strict sequential 1-by-1 model fallback on genuine quota/unavailable errors:
 *   #1 gemini-live-1 -> #2 gemini-4-live -> #3 gemini-3.8-live -> #4 gemini-3.1-flash-live-preview -> #5 gemini-2.5-flash-native-audio-preview-12-2025
 * - Transient network errors retry SAME model first without skipping to the bottom!
 * - Universal realtimeInput.text wake greeting (works across all Live model generations!)
 * - Non-blocking async audio upload (sendAudioText) + snappy VAD (START_HIGH / END_HIGH / 500ms)
 */
public final class GeminiLiveClient {
    private static final String TAG = "DspGeminiLive";
    private static final String WS_BASE =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=";

    public static final String[] MODEL_CHAIN = {
            "models/gemini-live-1",
            "models/gemini-4-live",
            "models/gemini-3.8-live",
            "models/gemini-3.1-flash-live-preview",
            "models/gemini-2.5-flash-native-audio-preview-12-2025"
    };

    private static final long QUOTA_COOLDOWN_MS = 30L * 60L * 1000L;     // 30 min on genuine quota / 429 / unsupported
    private static final long OVERLOAD_COOLDOWN_MS = 5L * 60L * 1000L;   // 5 min on temporary overload / 1011

    public interface Listener {
        void onConnectedReady(String activeModel, boolean isFallback);
        void onModelAudio(byte[] pcm24k);
        void onUserTranscript(String text);
        void onModelTranscript(String text);
        void onInterrupted();
        void onTurnComplete();
        void onToolStarted(String badgeText);
        void onToolFinished();
        void onStatusWhisper(String text);
        void onError(String message);
        void onClosed(String reason);
        boolean onRequestScreenCapture();
        void onRequestCloseAssistant();
    }

    private final Context appContext;
    private final Listener listener;
    private final ExecutorService toolExecutor = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());

    private SimpleWebSocket ws;
    private int modelIndex = 0;
    private int reconnectAttempts = 0;
    private boolean omitOptionalConfig = false;
    private boolean skipCloudGreeting = false;
    private boolean greetingSentThisSession = false;
    private boolean loggedAudioInCurrentTurn = false;
    private long connectStartElapsedMs = 0L;
    private volatile boolean setupComplete = false;
    private volatile boolean closed = false;

    public GeminiLiveClient(Context ctx, Listener listener) {
        this.appContext = ctx.getApplicationContext();
        this.listener = listener;
        this.modelIndex = pickInitialModelIndex();
    }

    public static String getNextPreferredModelShort(Context ctx) {
        for (String m : MODEL_CHAIN) {
            if (!Prefs.isModelInCooldown(ctx, m)) {
                return shortModelName(m);
            }
        }
        return shortModelName(MODEL_CHAIN[0]);
    }

    private int pickInitialModelIndex() {
        for (int i = 0; i < MODEL_CHAIN.length; i++) {
            if (!Prefs.isModelInCooldown(appContext, MODEL_CHAIN[i])) {
                return i;
            }
        }
        Prefs.clearAllModelCooldowns(appContext);
        return 0;
    }

    public void connect(boolean skipCloudGreeting) {
        this.skipCloudGreeting = skipCloudGreeting;
        String apiKey = Prefs.getGeminiApiKey(appContext);
        if (apiKey.isEmpty()) {
            listener.onError("尚未填写 Gemini API Key");
            return;
        }
        connectWithCurrentModel(apiKey);
    }

    private void connectWithCurrentModel(String apiKey) {
        if (closed) return;
        setupComplete = false;
        loggedAudioInCurrentTurn = false;
        connectStartElapsedMs = SystemClock.elapsedRealtime();
        final String currentModel = MODEL_CHAIN[modelIndex];
        Log.i(TAG, "Connecting to " + currentModel + " (idx=" + modelIndex + ", omitOpt=" + omitOptionalConfig + ")");

        try {
            String url = WS_BASE + URLEncoder.encode(apiKey, StandardCharsets.UTF_8.name());
            final SimpleWebSocket thisWs = new SimpleWebSocket(url, new SimpleWebSocket.Listener() {
                @Override
                public void onOpen() {
                    sendSetupMessage(currentModel);
                }

                @Override
                public void onMessage(String text) {
                    handleServerJson(text, currentModel, apiKey);
                }

                @Override
                public void onClosed(int code, String reason) {
                    if (closed) return;
                    String r = reason != null ? reason : "";
                    Log.w(TAG, "WS closed model=" + currentModel + " setup=" + setupComplete + " code=" + code + " reason=" + r);

                    // If setup failed with 1007 (invalid argument), retry SAME model once without optional thinking/VAD
                    if (!setupComplete && code == 1007 && !omitOptionalConfig) {
                        omitOptionalConfig = true;
                        Prefs.appendLog(appContext, shortModelName(currentModel) + " setup 1007，兼容重试同模型: " + trimReason(r));
                        handler.postDelayed(() -> {
                            if (!closed) connectWithCurrentModel(apiKey);
                        }, 200L);
                        return;
                    }

                    // Genuine quota / 429 / unsupported / model-not-found -> step sequentially to NEXT model
                    if (isQuotaOrModelError(code, r) || (!setupComplete && code != 1006)) {
                        long cd = isHardQuotaOrUnsupported(code, r) ? QUOTA_COOLDOWN_MS : OVERLOAD_COOLDOWN_MS;
                        if (tryFallbackNextModel(currentModel, apiKey, "code=" + code + " " + trimReason(r), cd)) {
                            return;
                        }
                    } else if (reconnectAttempts < 1 && code != 1000) {
                        // Transient network drop (e.g. 1006 / Wi-Fi <-> 5G): retry SAME model without cooling down!
                        reconnectAttempts++;
                        listener.onStatusWhisper("网络波动，重连 " + shortModelName(currentModel) + "...");
                        handler.postDelayed(() -> {
                            if (!closed) connectWithCurrentModel(apiKey);
                        }, 700L);
                        return;
                    }

                    closed = true;
                    listener.onClosed(r.isEmpty() ? ("连接已断开 (" + code + ")") : r);
                }

                @Override
                public void onFailure(Throwable error) {
                    if (closed) return;
                    String msg = error.getMessage() != null ? error.getMessage() : error.toString();
                    Log.w(TAG, "WS failure model=" + currentModel + " err=" + msg);

                    if (isQuotaOrModelError(0, msg)) {
                        long cd = isHardQuotaOrUnsupported(0, msg) ? QUOTA_COOLDOWN_MS : OVERLOAD_COOLDOWN_MS;
                        if (tryFallbackNextModel(currentModel, apiKey, trimReason(msg), cd)) {
                            return;
                        }
                    } else if (reconnectAttempts < 1) {
                        reconnectAttempts++;
                        listener.onStatusWhisper("网络波动，重连中...");
                        handler.postDelayed(() -> {
                            if (!closed) connectWithCurrentModel(apiKey);
                        }, 750L);
                        return;
                    }

                    closed = true;
                    listener.onError("连接失败: " + msg);
                }
            });
            this.ws = thisWs;
            thisWs.connect();
        } catch (Throwable t) {
            listener.onError("启动连接异常: " + t.getMessage());
        }
    }

    private boolean tryFallbackNextModel(String failedModel, String apiKey, String why, long cooldownMs) {
        Prefs.markModelCooldown(appContext, failedModel, cooldownMs);
        int next = modelIndex + 1;
        while (next < MODEL_CHAIN.length && Prefs.isModelInCooldown(appContext, MODEL_CHAIN[next])) {
            next++;
        }
        if (next >= MODEL_CHAIN.length) {
            return false;
        }
        modelIndex = next;
        omitOptionalConfig = false;
        reconnectAttempts = 0;
        String nextModel = MODEL_CHAIN[modelIndex];
        Prefs.appendLog(appContext, "顺延兜底: " + shortModelName(failedModel) + " (" + why + ") -> " + shortModelName(nextModel));
        Log.i(TAG, "Sequential fallback " + failedModel + " (" + why + ") -> " + nextModel);
        listener.onStatusWhisper("切至 " + shortModelName(nextModel) + "...");
        if (ws != null) {
            try { ws.close(1000, "fallback"); } catch (Throwable ignored) {}
            ws = null;
        }
        handler.postDelayed(() -> {
            if (!closed) connectWithCurrentModel(apiKey);
        }, 200L);
        return true;
    }

    private static boolean isQuotaOrModelError(int code, String reason) {
        if (code == 1008 || code == 1011 || code == 1013) return true;
        if (reason == null) return false;
        String low = reason.toLowerCase(Locale.ROOT);
        return low.contains("quota")
                || low.contains("resource_exhausted")
                || low.contains("rate_limit")
                || low.contains("429")
                || low.contains("too many")
                || low.contains("not found")
                || low.contains("unsupported")
                || low.contains("overloaded")
                || low.contains("unavailable")
                || low.contains("limit");
    }

    private static boolean isHardQuotaOrUnsupported(int code, String reason) {
        if (code == 1008) return true;
        if (reason == null) return false;
        String low = reason.toLowerCase(Locale.ROOT);
        return low.contains("quota")
                || low.contains("resource_exhausted")
                || low.contains("429")
                || low.contains("not found")
                || low.contains("unsupported");
    }

    private void sendSetupMessage(String modelName) {
        try {
            String voice = Prefs.getGeminiVoice(appContext);
            // Legacy 3.8 / 3.1 / 2.5 fallback voice compatibility (Fola is native on live-1 / 4-live)
            if (modelIndex >= 2 && "Fola".equalsIgnoreCase(voice)) {
                voice = "Aoede";
            }

            StringBuilder sys = new StringBuilder();
            sys.append("你是极速全能语音助手，回复极简干脆（通常半句到一句话），能用工具直接办立刻调用，绝不反问、绝不念Markdown。\n");
            sys.append("语言：默认普通话；用户说粤语就用粤语；仅明确要求时切外语，杂音绝不切俄语。\n");
            sys.append("高频规则：1.淘宝/拼多多/京东/抖音/当前App搜商品或内容一律直接调 search_in_app（绝不要问输入框，也不要误用 googleSearch）；2.微信或输入框写字调 input_text_on_screen（微信自动复制剪贴板后一句话提醒点输入法粘贴）；3.米家严格走白名单(ha_inspect_home/ha_control_device)；4.说退出/退下/下线/拜拜/再见立刻调 close_assistant；5.看屏 look_at_screen，手电筒/音量/切歌 device_control，备忘 manage_notes，付款码/扫一扫 open_shortcut，导航 navigate_to，拨号 make_phone_call，开App open_app，闹钟 set_alarm_or_timer。\n");
            sys.append(HomeAssistantClient.buildCompactPromptDirectory());

            List<String> notes = Prefs.getNotes(appContext);
            if (!notes.isEmpty()) {
                sys.append("\n用户本地个人记忆：\n");
                int limit = Math.min(notes.size(), 10);
                for (int i = 0; i < limit; i++) {
                    sys.append(i + 1).append(". ").append(notes.get(i)).append('\n');
                }
            }

            String extraPrompt = Prefs.getCustomPrompt(appContext);
            if (!extraPrompt.isEmpty()) {
                sys.append("\n用户偏好：").append(extraPrompt);
            }

            JSONObject prebuiltVoice = new JSONObject();
            prebuiltVoice.put("voiceName", voice);
            JSONObject voiceConfig = new JSONObject();
            voiceConfig.put("prebuiltVoiceConfig", prebuiltVoice);
            JSONObject speechConfig = new JSONObject();
            speechConfig.put("voiceConfig", voiceConfig);

            JSONArray modalities = new JSONArray();
            modalities.put("AUDIO");

            JSONObject genConfig = new JSONObject();
            genConfig.put("responseModalities", modalities);
            genConfig.put("speechConfig", speechConfig);
            // Lock MINIMAL thinking on gemini-live-1 & gemini-4-live for ultra-low latency (omit on 3.8 per docs)
            if (!omitOptionalConfig && modelIndex <= 1) {
                JSONObject thinkingCfg = new JSONObject();
                thinkingCfg.put("thinkingLevel", "MINIMAL");
                genConfig.put("thinkingConfig", thinkingCfg);
            }

            JSONObject sysPart = new JSONObject();
            sysPart.put("text", sys.toString());
            JSONArray sysParts = new JSONArray();
            sysParts.put(sysPart);
            JSONObject sysInstruction = new JSONObject();
            sysInstruction.put("parts", sysParts);

            JSONObject setup = new JSONObject();
            setup.put("model", modelName);
            setup.put("generationConfig", genConfig);
            setup.put("systemInstruction", sysInstruction);
            if (!omitOptionalConfig) {
                // Snappy balanced VAD: instant voice pickup + 500ms fast turn end
                JSONObject aad = new JSONObject();
                aad.put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH");
                aad.put("prefixPaddingMs", 80);
                aad.put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH");
                aad.put("silenceDurationMs", 500);
                JSONObject rtInputConfig = new JSONObject();
                rtInputConfig.put("automaticActivityDetection", aad);
                setup.put("realtimeInputConfig", rtInputConfig);
            }
            setup.put("inputAudioTranscription", new JSONObject());
            setup.put("outputAudioTranscription", new JSONObject());
            setup.put("tools", AssistantTools.buildToolDeclarations());

            JSONObject root = new JSONObject();
            root.put("setup", setup);

            if (ws != null) {
                ws.sendText(root.toString());
            }
        } catch (Throwable t) {
            Log.e(TAG, "sendSetupMessage error", t);
            listener.onError("配置会话失败: " + t.getMessage());
        }
    }

    /** Universal realtimeInput.text trigger (skipped when local instant cached "我在" already played!). */
    private void sendWakeGreetingTrigger() {
        if (closed || !setupComplete || ws == null || greetingSentThisSession || skipCloudGreeting) return;
        if (!Prefs.isWakeGreetingEnabled(appContext)) return;
        greetingSentThisSession = true;
        try {
            JSONObject rt = new JSONObject();
            rt.put("text", "用户刚刚语音唤醒了你，请立刻只用自然轻快的普通话回复两个字：我在");
            JSONObject root = new JSONObject();
            root.put("realtimeInput", rt);
            ws.sendText(root.toString());
        } catch (Throwable ignored) {}
    }

    public void sendAudioChunk16k(byte[] pcm16k) {
        if (closed || !setupComplete || ws == null || pcm16k == null || pcm16k.length == 0) return;
        try {
            String b64 = Base64.encodeToString(pcm16k, Base64.NO_WRAP);
            String payload = "{\"realtimeInput\":{\"audio\":{\"mimeType\":\"audio/pcm;rate=16000\",\"data\":\""
                    + b64 + "\"}}}";
            ws.sendAudioText(payload);
        } catch (Throwable ignored) {}
    }

    public void sendAudioStreamEnd() {
        if (closed || !setupComplete || ws == null) return;
        try {
            ws.sendText("{\"realtimeInput\":{\"audioStreamEnd\":true}}");
        } catch (Throwable ignored) {}
    }

    public boolean sendScreenJpegFrame(byte[] jpegBytes) {
        if (closed || !setupComplete || ws == null || jpegBytes == null || jpegBytes.length == 0) return false;
        try {
            String b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP);
            JSONObject video = new JSONObject();
            video.put("mimeType", "image/jpeg");
            video.put("data", b64);
            JSONObject rt = new JSONObject();
            rt.put("video", video);
            JSONObject root = new JSONObject();
            root.put("realtimeInput", rt);
            return ws.sendText(root.toString());
        } catch (Throwable t) {
            return false;
        }
    }

    private void handleServerJson(String raw, String currentModel, String apiKey) {
        try {
            JSONObject msg = new JSONObject(raw);

            if (msg.has("setupComplete")) {
                setupComplete = true;
                long ms = SystemClock.elapsedRealtime() - connectStartElapsedMs;
                Log.i(TAG, "setupComplete on " + currentModel + " in " + ms + "ms");
                Prefs.appendLog(appContext, "Live 已连接: " + shortModelName(currentModel) + " (" + ms + "ms)");
                listener.onConnectedReady(currentModel, modelIndex > 0);
                sendWakeGreetingTrigger();
                return;
            }

            if (msg.has("error")) {
                JSONObject err = msg.optJSONObject("error");
                String m = err != null ? err.optString("message", raw) : raw;
                Log.w(TAG, "Server error on " + currentModel + ": " + m);
                if (isQuotaOrModelError(0, m)) {
                    long cd = isHardQuotaOrUnsupported(0, m) ? QUOTA_COOLDOWN_MS : OVERLOAD_COOLDOWN_MS;
                    if (tryFallbackNextModel(currentModel, apiKey, trimReason(m), cd)) {
                        return;
                    }
                }
                listener.onError("Gemini 错误: " + m);
                return;
            }

            if (msg.has("toolCall")) {
                JSONObject tc = msg.optJSONObject("toolCall");
                if (tc != null) {
                    JSONArray calls = tc.optJSONArray("functionCalls");
                    if (calls != null && calls.length() > 0) {
                        handleFunctionCalls(calls);
                    }
                }
            }

            if (msg.has("serverContent")) {
                JSONObject sc = msg.optJSONObject("serverContent");
                if (sc != null) {
                    if (sc.optBoolean("interrupted", false)) {
                        Log.i(TAG, "Model interrupted by user");
                        loggedAudioInCurrentTurn = false;
                        listener.onInterrupted();
                    }
                    JSONObject inTx = sc.optJSONObject("inputTranscription");
                    if (inTx != null) {
                        String t = inTx.optString("text", "");
                        if (!t.isEmpty()) {
                            Log.d(TAG, "UserTx: " + t);
                            listener.onUserTranscript(t);
                        }
                    }
                    JSONObject outTx = sc.optJSONObject("outputTranscription");
                    if (outTx != null) {
                        String t = outTx.optString("text", "");
                        if (!t.isEmpty()) listener.onModelTranscript(t);
                    }
                    JSONObject modelTurn = sc.optJSONObject("modelTurn");
                    if (modelTurn != null) {
                        JSONArray parts = modelTurn.optJSONArray("parts");
                        if (parts != null) {
                            for (int i = 0; i < parts.length(); i++) {
                                JSONObject part = parts.optJSONObject(i);
                                if (part == null) continue;
                                JSONObject inlineData = part.optJSONObject("inlineData");
                                if (inlineData != null) {
                                    String data = inlineData.optString("data", "");
                                    if (!data.isEmpty()) {
                                        if (!loggedAudioInCurrentTurn) {
                                            loggedAudioInCurrentTurn = true;
                                            Log.i(TAG, "First model audio chunk received");
                                        }
                                        byte[] pcm = Base64.decode(data, Base64.DEFAULT);
                                        listener.onModelAudio(pcm);
                                    }
                                }
                            }
                        }
                    }
                    if (sc.optBoolean("turnComplete", false)) {
                        Log.i(TAG, "Model turnComplete");
                        loggedAudioInCurrentTurn = false;
                        listener.onTurnComplete();
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Parse server message error: " + t.getMessage());
        }
    }

    private void handleFunctionCalls(JSONArray calls) {
        toolExecutor.execute(() -> {
            if (closed) return;
            try {
                JSONArray responses = new JSONArray();
                for (int i = 0; i < calls.length(); i++) {
                    JSONObject call = calls.optJSONObject(i);
                    if (call == null) continue;
                    String id = call.optString("id", "");
                    String name = call.optString("name", "");
                    JSONObject args = call.optJSONObject("args");

                    listener.onToolStarted("执行中...");
                    JSONObject result;
                    try {
                        result = AssistantTools.executeTool(appContext, name, args,
                                new AssistantTools.HostActions() {
                                    @Override
                                    public void onToolStatusBadge(String badgeText) {
                                        listener.onStatusWhisper(badgeText);
                                    }

                                    @Override
                                    public boolean onCaptureAndSendScreen() {
                                        return listener.onRequestScreenCapture();
                                    }

                                    @Override
                                    public void onRequestCloseAssistant() {
                                        listener.onRequestCloseAssistant();
                                    }
                                });
                    } finally {
                        listener.onToolFinished();
                    }

                    JSONObject fnResp = new JSONObject();
                    if (!id.isEmpty()) fnResp.put("id", id);
                    fnResp.put("name", name);
                    fnResp.put("response", result);
                    responses.put(fnResp);
                }

                JSONObject toolResp = new JSONObject();
                toolResp.put("functionResponses", responses);
                JSONObject root = new JSONObject();
                root.put("toolResponse", toolResp);

                if (ws != null && !closed) {
                    ws.sendText(root.toString());
                }
            } catch (Throwable t) {
                Log.e(TAG, "handleFunctionCalls error", t);
            }
        });
    }

    public boolean isReady() {
        return setupComplete && !closed;
    }

    public void close() {
        if (!closed) {
            closed = true;
            setupComplete = false;
            handler.removeCallbacksAndMessages(null);
            if (ws != null) {
                ws.close(1000, "user_hangup");
                ws = null;
            }
            toolExecutor.shutdownNow();
        }
    }

    private static String trimReason(String r) {
        if (r == null) return "";
        String clean = r.replace('\n', ' ').trim();
        return clean.length() > 64 ? clean.substring(0, 64) + "…" : clean;
    }

    private static String shortModelName(String full) {
        return full != null && full.startsWith("models/") ? full.substring(7) : String.valueOf(full);
    }
}
