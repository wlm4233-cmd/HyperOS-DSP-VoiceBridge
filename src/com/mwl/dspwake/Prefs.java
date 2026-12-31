package com.mwl.dspwake;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public final class Prefs {
    private static final String PREF_NAME = "dsp_wake_bridge_prefs";
    private static final String SECRET_PREF_NAME = "dsp_live_secrets";

    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_GUARD_POWER_ASSIST = "guard_power_assist";
    public static final String KEY_TARGET_MODE = "target_mode";
    public static final String KEY_DISMISS_DELAY_MS = "dismiss_delay_ms";
    public static final String KEY_LOGS = "event_logs";

    public static final String KEY_GEMINI_API_KEY = "gemini_api_key";
    public static final String KEY_GEMINI_VOICE = "gemini_voice";
    public static final String KEY_HA_URL = "ha_url";
    public static final String KEY_HA_FALLBACK_URL = "ha_fallback_url";
    public static final String KEY_HA_TOKEN = "ha_token";
    public static final String KEY_CUSTOM_PROMPT = "custom_prompt";
    public static final String KEY_IDLE_TIMEOUT_SEC = "idle_timeout_sec";
    public static final String KEY_WAKE_GREETING = "wake_greeting";
    public static final String KEY_LOCAL_NOTES = "local_notes_json";
    public static final String KEY_MODEL_COOLDOWN_PREFIX = "cooldown_";
    public static final String KEY_COOLDOWN_SCHEMA_VER = "cooldown_schema_ver";
    private static final int CURRENT_COOLDOWN_SCHEMA_VER = 260;

    public static final String MODE_GEMINI_LIVE_OVERLAY = "gemini_live_overlay";
    public static final String MODE_CHATGPT_OVERLAY = "chatgpt_overlay";
    public static final String MODE_AUTO = "auto";
    public static final String MODE_CHATGPT = "chatgpt";
    public static final String MODE_GEMINI_LIVE = "gemini_live";
    public static final String MODE_GEMINI_MIC = "gemini_mic";

    public static final String DEFAULT_HA_URL = "http://100.x.x.x:8123";
    public static final String DEFAULT_HA_FALLBACK_URL = "http://192.168.1.10:8123";
    public static final String DEFAULT_VOICE = "Fola";
    public static final int DEFAULT_IDLE_TIMEOUT_SEC = 15;

    private Prefs() {}

    public static SharedPreferences get(Context ctx) {
        Context dps = ctx.createDeviceProtectedStorageContext();
        return dps.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    private static SharedPreferences getSecrets(Context ctx) {
        try {
            return ctx.getApplicationContext().getSharedPreferences(SECRET_PREF_NAME, Context.MODE_PRIVATE);
        } catch (IllegalStateException e) {
            return null;
        }
    }

    public static boolean isEnabled(Context ctx) {
        return get(ctx).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context ctx, boolean enabled) {
        get(ctx).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static boolean isGuardPowerAssist(Context ctx) {
        return get(ctx).getBoolean(KEY_GUARD_POWER_ASSIST, true);
    }

    public static void setGuardPowerAssist(Context ctx, boolean enabled) {
        get(ctx).edit().putBoolean(KEY_GUARD_POWER_ASSIST, enabled).apply();
    }

    public static String getTargetMode(Context ctx) {
        return get(ctx).getString(KEY_TARGET_MODE, MODE_GEMINI_LIVE_OVERLAY);
    }

    public static void setTargetMode(Context ctx, String mode) {
        get(ctx).edit().putString(KEY_TARGET_MODE, mode).apply();
    }

    public static int getDismissDelayMs(Context ctx) {
        return get(ctx).getInt(KEY_DISMISS_DELAY_MS, 200);
    }

    public static int getIdleTimeoutSec(Context ctx) {
        return get(ctx).getInt(KEY_IDLE_TIMEOUT_SEC, DEFAULT_IDLE_TIMEOUT_SEC);
    }

    public static void setIdleTimeoutSec(Context ctx, int sec) {
        get(ctx).edit().putInt(KEY_IDLE_TIMEOUT_SEC, Math.max(8, Math.min(110, sec))).apply();
    }

    public static boolean isWakeGreetingEnabled(Context ctx) {
        return get(ctx).getBoolean(KEY_WAKE_GREETING, true);
    }

    public static void setWakeGreetingEnabled(Context ctx, boolean enabled) {
        get(ctx).edit().putBoolean(KEY_WAKE_GREETING, enabled).apply();
    }

    public static String getGeminiApiKey(Context ctx) {
        SharedPreferences sp = getSecrets(ctx);
        return sp != null ? sp.getString(KEY_GEMINI_API_KEY, "").trim() : "";
    }

    public static void setGeminiApiKey(Context ctx, String key) {
        SharedPreferences sp = getSecrets(ctx);
        if (sp != null) sp.edit().putString(KEY_GEMINI_API_KEY, key != null ? key.trim() : "").apply();
    }

    public static String getGeminiVoice(Context ctx) {
        return get(ctx).getString(KEY_GEMINI_VOICE, DEFAULT_VOICE);
    }

    public static void setGeminiVoice(Context ctx, String voice) {
        get(ctx).edit().putString(KEY_GEMINI_VOICE, voice != null && !voice.isEmpty() ? voice : DEFAULT_VOICE).apply();
    }

    public static String getHaUrl(Context ctx) {
        String u = get(ctx).getString(KEY_HA_URL, DEFAULT_HA_URL).trim();
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    public static void setHaUrl(Context ctx, String url) {
        String clean = url != null ? url.trim() : "";
        while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        get(ctx).edit().putString(KEY_HA_URL, clean).apply();
    }

    public static String getHaFallbackUrl(Context ctx) {
        String u = get(ctx).getString(KEY_HA_FALLBACK_URL, DEFAULT_HA_FALLBACK_URL).trim();
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    public static void setHaFallbackUrl(Context ctx, String url) {
        String clean = url != null ? url.trim() : "";
        while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        get(ctx).edit().putString(KEY_HA_FALLBACK_URL, clean).apply();
    }

    public static String getHaToken(Context ctx) {
        SharedPreferences sp = getSecrets(ctx);
        return sp != null ? sp.getString(KEY_HA_TOKEN, "").trim() : "";
    }

    public static void setHaToken(Context ctx, String token) {
        SharedPreferences sp = getSecrets(ctx);
        if (sp != null) sp.edit().putString(KEY_HA_TOKEN, token != null ? token.trim() : "").apply();
    }

    public static String getCustomPrompt(Context ctx) {
        return get(ctx).getString(KEY_CUSTOM_PROMPT, "");
    }

    public static void setCustomPrompt(Context ctx, String prompt) {
        get(ctx).edit().putString(KEY_CUSTOM_PROMPT, prompt != null ? prompt.trim() : "").apply();
    }

    // --- Model fallback cooldown (per-model cooldown on genuine quota/unavailable) ---
    public static void ensureFreshCooldownSchema(Context ctx) {
        SharedPreferences sp = get(ctx);
        if (sp.getInt(KEY_COOLDOWN_SCHEMA_VER, 0) < CURRENT_COOLDOWN_SCHEMA_VER) {
            clearAllModelCooldowns(ctx);
            sp.edit().putInt(KEY_COOLDOWN_SCHEMA_VER, CURRENT_COOLDOWN_SCHEMA_VER).apply();
        }
    }

    public static long getModelCooldownRemainingMin(Context ctx, String model) {
        ensureFreshCooldownSchema(ctx);
        long until = get(ctx).getLong(KEY_MODEL_COOLDOWN_PREFIX + model, 0L);
        long rem = until - System.currentTimeMillis();
        return rem > 0 ? Math.max(1L, (rem + 59999L) / 60000L) : 0L;
    }

    public static boolean isModelInCooldown(Context ctx, String model) {
        ensureFreshCooldownSchema(ctx);
        long until = get(ctx).getLong(KEY_MODEL_COOLDOWN_PREFIX + model, 0L);
        return System.currentTimeMillis() < until;
    }

    public static void markModelCooldown(Context ctx, String model, long durationMs) {
        get(ctx).edit().putLong(KEY_MODEL_COOLDOWN_PREFIX + model, System.currentTimeMillis() + durationMs).apply();
    }

    public static void clearAllModelCooldowns(Context ctx) {
        SharedPreferences sp = get(ctx);
        SharedPreferences.Editor ed = sp.edit();
        for (String k : sp.getAll().keySet()) {
            if (k.startsWith(KEY_MODEL_COOLDOWN_PREFIX)) ed.remove(k);
        }
        ed.apply();
    }

    // --- Local encrypted personal notes / memory ---
    public static synchronized List<String> getNotes(Context ctx) {
        List<String> list = new ArrayList<>();
        SharedPreferences sp = getSecrets(ctx);
        if (sp == null) return list;
        String raw = sp.getString(KEY_LOCAL_NOTES, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "").trim();
                if (!s.isEmpty()) list.add(s);
            }
        } catch (Throwable ignored) {}
        return list;
    }

    public static synchronized void saveNotes(Context ctx, List<String> notes) {
        SharedPreferences sp = getSecrets(ctx);
        if (sp == null) return;
        JSONArray arr = new JSONArray();
        int cap = Math.min(notes.size(), 25);
        for (int i = 0; i < cap; i++) {
            String s = notes.get(i).trim();
            if (!s.isEmpty()) arr.put(s);
        }
        sp.edit().putString(KEY_LOCAL_NOTES, arr.toString()).apply();
    }

    public static synchronized void appendLog(Context ctx, String msg) {
        String ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        String line = ts + " " + msg;
        String prev = get(ctx).getString(KEY_LOGS, "");
        String[] lines = prev.isEmpty() ? new String[0] : prev.split("\n");
        StringBuilder sb = new StringBuilder(line);
        int limit = Math.min(lines.length, 28);
        for (int i = 0; i < limit; i++) {
            sb.append('\n').append(lines[i]);
        }
        get(ctx).edit().putString(KEY_LOGS, sb.toString()).apply();
    }

    public static String getLogs(Context ctx) {
        return get(ctx).getString(KEY_LOGS, "(暂无触发记录)");
    }
}
