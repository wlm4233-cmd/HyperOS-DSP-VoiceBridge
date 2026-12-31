package com.mwl.dspwake;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQ_PERMS = 1001;
    private static final String[] VOICES = {"Fola", "Aoede", "Puck", "Kore", "Fenrir", "Zephyr", "Leda", "Charon"};
    private static final String[] VOICE_LABELS = {
            "Fola（默认 · 自然均衡）",
            "Aoede（清澈女声 · 全模型通用）",
            "Puck（活泼男声）",
            "Kore（温柔知性）",
            "Fenrir（沉稳男声）",
            "Zephyr（明亮轻快）",
            "Leda（柔和细腻）",
            "Charon（磁性低沉）"
    };
    private static final int[] TIMEOUT_VALS = {15, 20, 30, 60};
    private static final String[] TIMEOUT_LABELS = {"15 秒（推荐 · 干脆省电）", "20 秒", "30 秒", "60 秒"};

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private TextView statusText;
    private TextView testResultText;
    private TextView notesText;
    private TextView logText;
    private EditText etGeminiKey;
    private EditText etHaUrl;
    private EditText etHaFallback;
    private EditText etHaToken;
    private EditText etCustomPrompt;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF0A0E1A);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, dp(22), pad, dp(36));
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("DSP 语音唤醒桥 v2.6");
        title.setTextColor(0xFFF8FAFC);
        title.setTextSize(22f);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("底部全穿透彩色星极光 · 极小双开关 · 4 模型兜底 · 米家白名单直控");
        subtitle.setTextColor(0xFF7DD3FC);
        subtitle.setTextSize(12f);
        subtitle.setPadding(0, dp(4), 0, dp(14));
        root.addView(subtitle);

        // Card 1: Status & Core Switches
        LinearLayout statusCard = makeCard();
        statusText = new TextView(this);
        statusText.setTextColor(0xFFCBD5E1);
        statusText.setTextSize(12.5f);
        statusText.setLineSpacing(dp(3), 1f);
        statusCard.addView(statusText);

        Switch sw = new Switch(this);
        sw.setText("启用 DSP 硬件语音唤醒转发");
        sw.setTextColor(0xFFF1F5F9);
        sw.setPadding(0, dp(12), 0, dp(4));
        sw.setChecked(Prefs.isEnabled(this));
        sw.setOnCheckedChangeListener((b, checked) -> {
            Prefs.setEnabled(this, checked);
            refresh();
        });
        statusCard.addView(sw);

        Switch swGuard = new Switch(this);
        swGuard.setText("重启自动守护电源键默认助理");
        swGuard.setTextColor(0xFFF1F5F9);
        swGuard.setPadding(0, dp(4), 0, dp(4));
        swGuard.setChecked(Prefs.isGuardPowerAssist(this));
        swGuard.setOnCheckedChangeListener((b, checked) -> {
            Prefs.setGuardPowerAssist(this, checked);
            if (checked) {
                DspBridgeAccessibilityService.syncAssistantVoiceInteraction(this, "ui_toggle");
            }
            refresh();
        });
        statusCard.addView(swGuard);

        Switch swGreet = new Switch(this);
        swGreet.setText("唤醒后由 Gemini 音色回复「我在」（并锚定中文防外语误判）");
        swGreet.setTextColor(0xFFF1F5F9);
        swGreet.setPadding(0, dp(4), 0, dp(4));
        swGreet.setChecked(Prefs.isWakeGreetingEnabled(this));
        swGreet.setOnCheckedChangeListener((b, checked) -> Prefs.setWakeGreetingEnabled(this, checked));
        statusCard.addView(swGreet);
        root.addView(statusCard);

        // Card 2: Wake Target Mode
        LinearLayout modeCard = makeCard();
        modeCard.addView(makeSectionTitle("硬件 DSP 唤醒后的目标模式"));

        RadioGroup rg = new RadioGroup(this);
        String[][] modes = {
                {Prefs.MODE_GEMINI_LIVE_OVERLAY, "【推荐】Gemini Live A3 极简置顶浮窗（永远置顶 · 控米家/微信打字/看屏/手电筒/付款码）"},
                {Prefs.MODE_CHATGPT_OVERLAY, "ChatGPT 官方蓝球悬浮窗"},
                {Prefs.MODE_AUTO, "跟随系统默认数字助理"},
                {Prefs.MODE_CHATGPT, "固定直达 ChatGPT App 实时语音"},
                {Prefs.MODE_GEMINI_LIVE, "固定直达 Gemini App Live"}
        };
        String curMode = Prefs.getTargetMode(this);
        for (int i = 0; i < modes.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setId(1000 + i);
            rb.setText(modes[i][1]);
            rb.setTextColor(0xFFE2E8F0);
            rb.setTextSize(13f);
            rb.setPadding(dp(4), dp(6), dp(4), dp(6));
            rb.setTag(modes[i][0]);
            rg.addView(rb);
            if (modes[i][0].equals(curMode)) rb.setChecked(true);
        }
        rg.setOnCheckedChangeListener((group, checkedId) -> {
            RadioButton rb = group.findViewById(checkedId);
            if (rb != null && rb.getTag() != null) {
                Prefs.setTargetMode(this, rb.getTag().toString());
                refresh();
            }
        });
        modeCard.addView(rg);
        root.addView(modeCard);

        // Card 3: Gemini Live & Home Assistant Configuration
        LinearLayout cfgCard = makeCard();
        cfgCard.addView(makeSectionTitle("Gemini Live（4 模型兜底）与米家 HA 配置"));

        TextView chainHint = new TextView(this);
        chainHint.setText("单 Key 自动兜底顺位：gemini-live-1 → gemini-4-live → gemini-3.8-live → gemini-3.1-flash-live-preview（配额耗尽自动无痛切换）。密钥仅加密保存在本机，待机 0 联网 0 耗电。");
        chainHint.setTextColor(0xFF94A3B8);
        chainHint.setTextSize(11.5f);
        chainHint.setPadding(0, 0, 0, dp(8));
        cfgCard.addView(chainHint);

        cfgCard.addView(makeFieldLabel("Google AI Studio 免费 Gemini API Key"));
        etGeminiKey = makeInput("AIzaSy...", Prefs.getGeminiApiKey(this), true);
        cfgCard.addView(etGeminiKey);

        cfgCard.addView(makeFieldLabel("AI 语音音色（回退旧模型时自动兼容 Aoede）"));
        Spinner spVoice = new Spinner(this);
        spVoice.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, VOICE_LABELS));
        String savedVoice = Prefs.getGeminiVoice(this);
        for (int i = 0; i < VOICES.length; i++) {
            if (VOICES[i].equalsIgnoreCase(savedVoice)) { spVoice.setSelection(i); break; }
        }
        spVoice.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (v instanceof TextView) ((TextView) v).setTextColor(0xFFF8FAFC);
                Prefs.setGeminiVoice(MainActivity.this, VOICES[pos]);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        cfgCard.addView(spVoice);

        cfgCard.addView(makeFieldLabel("无对话自动彻底退出时间"));
        Spinner spTimeout = new Spinner(this);
        spTimeout.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, TIMEOUT_LABELS));
        int curSec = Prefs.getIdleTimeoutSec(this);
        for (int i = 0; i < TIMEOUT_VALS.length; i++) {
            if (TIMEOUT_VALS[i] == curSec) { spTimeout.setSelection(i); break; }
        }
        spTimeout.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                if (v instanceof TextView) ((TextView) v).setTextColor(0xFFF8FAFC);
                Prefs.setIdleTimeoutSec(MainActivity.this, TIMEOUT_VALS[pos]);
            }
            @Override public void onNothingSelected(AdapterView<?> p) {}
        });
        cfgCard.addView(spTimeout);

        cfgCard.addView(makeFieldLabel("Home Assistant 主地址（Tailscale，家里/外面全通）"));
        etHaUrl = makeInput(Prefs.DEFAULT_HA_URL, Prefs.getHaUrl(this), false);
        cfgCard.addView(etHaUrl);

        cfgCard.addView(makeFieldLabel("Home Assistant 内网备用地址（1.5s 快速回退）"));
        etHaFallback = makeInput(Prefs.DEFAULT_HA_FALLBACK_URL, Prefs.getHaFallbackUrl(this), false);
        cfgCard.addView(etHaFallback);

        cfgCard.addView(makeFieldLabel("Home Assistant 长期访问令牌（Long-Lived Token）"));
        etHaToken = makeInput("eyJhbGciOi...", Prefs.getHaToken(this), true);
        cfgCard.addView(etHaToken);

        cfgCard.addView(makeFieldLabel("个性化补充偏好（可选，默认已优先普通话/粤语）"));
        etCustomPrompt = makeInput("例如：我叫马龙，家住XX，店在XX", Prefs.getCustomPrompt(this), false);
        cfgCard.addView(etCustomPrompt);

        Button btnSave = makePrimaryButton("保存配置", 0xFF2563EB);
        btnSave.setOnClickListener(v -> {
            saveConfig();
            Toast.makeText(this, "配置已加密保存在本机", Toast.LENGTH_SHORT).show();
            refresh();
        });
        cfgCard.addView(btnSave);

        testResultText = new TextView(this);
        testResultText.setTextColor(0xFF7DD3FC);
        testResultText.setTextSize(12f);
        testResultText.setPadding(0, dp(8), 0, 0);
        testResultText.setVisibility(View.GONE);
        cfgCard.addView(testResultText);
        root.addView(cfgCard);

        // Card 4: Quick Actions & Diagnostics
        LinearLayout actCard = makeCard();
        actCard.addView(makeSectionTitle("预览与联调测试"));

        Button btnPreview = makePrimaryButton("✨ 立即唤起 A3 极简置顶悬浮窗", 0xFF0EA5E9);
        btnPreview.setOnClickListener(v -> {
            saveConfig();
            startActivity(new Intent(this, LiveVoiceOverlayActivity.class));
        });
        actCard.addView(btnPreview);

        Button btnTestHa = makePrimaryButton("测试米家 HA 白名单只读联调（不开关任何设备）", 0xFF059669);
        btnTestHa.setOnClickListener(v -> {
            saveConfig();
            showTestResult("正在测试连接 " + Prefs.getHaUrl(this) + " ...");
            new Thread(() -> showTestResult(HomeAssistantClient.testConnection(this)), "TestHA").start();
        });
        actCard.addView(btnTestHa);

        Button btnTestGemini = makeSecondaryButton("测试 Gemini API Key 连通性");
        btnTestGemini.setOnClickListener(v -> {
            saveConfig();
            testGeminiApi();
        });
        actCard.addView(btnTestGemini);

        Button btnResetCooldown = makeSecondaryButton("重置模型冷却（恢复首选 gemini-live-1）");
        btnResetCooldown.setOnClickListener(v -> {
            Prefs.clearAllModelCooldowns(this);
            Toast.makeText(this, "已恢复优先使用 gemini-live-1", Toast.LENGTH_SHORT).show();
            refresh();
        });
        actCard.addView(btnResetCooldown);

        Button btnPerms = makeSecondaryButton("一键检查/申请权限（麦克风/通讯录/拨号）");
        btnPerms.setOnClickListener(v -> requestAssistantPermissions());
        actCard.addView(btnPerms);

        Button btnA11y = makeSecondaryButton("打开无障碍设置");
        btnA11y.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        actCard.addView(btnA11y);
        root.addView(actCard);

        // Card 5: Local Personal Memory / Notes
        LinearLayout notesCard = makeCard();
        notesCard.addView(makeSectionTitle("本地个人记忆 / 语音备忘录"));
        notesText = new TextView(this);
        notesText.setTextColor(0xFFCBD5E1);
        notesText.setTextSize(12f);
        notesCard.addView(notesText);
        root.addView(notesCard);

        // Card 6: Event Logs
        LinearLayout logCard = makeCard();
        logCard.addView(makeSectionTitle("最近事件日志"));
        logText = new TextView(this);
        logText.setTextColor(0xFF94A3B8);
        logText.setTextSize(11f);
        logCard.addView(logText);
        root.addView(logCard);

        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        refresh();
    }

    private void saveConfig() {
        Prefs.setGeminiApiKey(this, etGeminiKey.getText().toString());
        Prefs.setHaUrl(this, etHaUrl.getText().toString());
        Prefs.setHaFallbackUrl(this, etHaFallback.getText().toString());
        Prefs.setHaToken(this, etHaToken.getText().toString());
        Prefs.setCustomPrompt(this, etCustomPrompt.getText().toString());
    }

    private void requestAssistantPermissions() {
        String[] wanted = {
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.POST_NOTIFICATIONS
        };
        List<String> missing = new ArrayList<>();
        for (String p : wanted) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        }
        if (missing.isEmpty()) {
            Toast.makeText(this, "所有权限已就绪！", Toast.LENGTH_SHORT).show();
        } else {
            requestPermissions(missing.toArray(new String[0]), REQ_PERMS);
        }
    }

    private void testGeminiApi() {
        String key = Prefs.getGeminiApiKey(this);
        if (key.isEmpty()) {
            showTestResult("请先填写 Gemini API Key 再测试");
            return;
        }
        showTestResult("正在测试连接 generativelanguage.googleapis.com (v1beta)...");
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                String urlStr = "https://generativelanguage.googleapis.com/v1beta/models/gemini-live-1?key="
                        + URLEncoder.encode(key, StandardCharsets.UTF_8.name());
                long t0 = System.currentTimeMillis();
                conn = (HttpURLConnection) new URL(urlStr).openConnection();
                conn.setConnectTimeout(6000);
                conn.setReadTimeout(6000);
                int code = conn.getResponseCode();
                long dt = System.currentTimeMillis() - t0;
                showTestResult(code == 200
                        ? ("✅ Gemini API Key 验证通过！models/gemini-live-1 可用 (" + dt + "ms)")
                        : ("⚠️ Gemini 返回 HTTP " + code + " (" + dt + "ms)"));
            } catch (Throwable t) {
                showTestResult("❌ Gemini 测试失败: " + t.getMessage());
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "TestGemini").start();
    }

    private void showTestResult(String msg) {
        mainHandler.post(() -> {
            testResultText.setText(msg);
            testResultText.setVisibility(View.VISIBLE);
        });
    }

    private void refresh() {
        boolean running = DspBridgeAccessibilityService.isRunning();
        boolean overlayOk = Settings.canDrawOverlays(this);
        boolean guardPerm = DspBridgeAccessibilityService.hasWriteSecureSettings(this);
        boolean micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        boolean keySet = !Prefs.getGeminiApiKey(this).isEmpty();
        boolean haSet = !Prefs.getHaToken(this).isEmpty();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        boolean ignoringBattery = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());

        StringBuilder sb = new StringBuilder();
        sb.append("无障碍（唤醒/看屏/微信输入）：").append(running ? "✅ 运行中" : "❌ 未开启").append('\n');
        sb.append("系统级永远置顶悬浮窗：").append(overlayOk ? "✅ 已授权" : "❌ 未开启").append('\n');
        sb.append("电源键守护 & 0耗电豁免：").append(guardPerm ? "✅" : "⚠️").append(" · ")
                .append(ignoringBattery ? "✅ 无限制" : "⚠️ 未豁免").append('\n');
        sb.append("语音与连接：麦克风 ").append(micOk ? "✅" : "❌")
                .append(" · Gemini Key ").append(keySet ? "✅" : "⚠️")
                .append(" · 米家 HA Token ").append(haSet ? "✅" : "⚠️").append('\n');
        sb.append("当前首选模型：").append(GeminiLiveClient.getNextPreferredModelShort(this));
        long cd0 = Prefs.getModelCooldownRemainingMin(this, GeminiLiveClient.MODEL_CHAIN[0]);
        if (cd0 > 0) {
            sb.append("（首选冷却剩 ").append(cd0).append(" 分钟后自动恢复）");
        }
        statusText.setText(sb.toString());

        List<String> notes = Prefs.getNotes(this);
        if (notes.isEmpty()) {
            notesText.setText("（暂无记忆：随时语音说「帮我记住：……」即可保存）");
        } else {
            StringBuilder nsb = new StringBuilder();
            for (int i = 0; i < notes.size(); i++) {
                if (i > 0) nsb.append('\n');
                nsb.append(i + 1).append(". ").append(notes.get(i));
            }
            notesText.setText(nsb.toString());
        }

        logText.setText(Prefs.getLogs(this));
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF111827);
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(1), 0x267DD3FC);
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        card.setLayoutParams(lp);
        return card;
    }

    private TextView makeSectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFFF8FAFC);
        tv.setTextSize(15f);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(0, 0, 0, dp(8));
        return tv;
    }

    private TextView makeFieldLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(0xFFCBD5E1);
        tv.setTextSize(12f);
        tv.setPadding(0, dp(8), 0, dp(4));
        return tv;
    }

    private EditText makeInput(String hint, String value, boolean secret) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(0xFF64748B);
        et.setText(value);
        et.setTextColor(0xFFF8FAFC);
        et.setTextSize(13.5f);
        et.setSingleLine(true);
        et.setPadding(dp(12), dp(10), dp(12), dp(10));
        et.setInputType(secret
                ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
                : (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF0B1120);
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), 0x3394A3B8);
        et.setBackground(bg);
        return et;
    }

    private Button makePrimaryButton(String text, int color) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(0xFFFFFFFF);
        b.setTextSize(13.5f);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(12));
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        b.setLayoutParams(lp);
        return b;
    }

    private Button makeSecondaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(0xFFE2E8F0);
        b.setTextSize(13f);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF1E293B);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), 0x3394A3B8);
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
