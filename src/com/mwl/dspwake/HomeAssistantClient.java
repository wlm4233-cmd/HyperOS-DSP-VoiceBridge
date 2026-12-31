package com.mwl.dspwake;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Strict Whitelist Home Assistant REST API client tailored to VM200 Xiaomi Home deployment.
 * - Primary: Tailscale http://100.x.x.x:8123 (works identically at home & on 4G/5G/external Wi-Fi).
 * - Fallback: Home LAN http://192.168.1.10:8123 (fast 1.5s timeout so external 192.168.31.x networks never stall).
 * - Hard-enforces exact entity_id + allowed_services whitelist from Codex audit (blocks stoves A/B,
 *   electric ball valve, cameras, fridge, washers, solar water heater, routers, locks).
 */
public final class HomeAssistantClient {
    private static final String TAG = "DspLiveHA";

    public static final class AllowedEntity {
        public final String entityId;
        public final String area;
        public final String name;
        public final String domain;
        public final Set<String> allowedServices;
        public final boolean stateful;

        AllowedEntity(String entityId, String area, String name, String domain, boolean stateful, String... services) {
            this.entityId = entityId;
            this.area = area;
            this.name = name;
            this.domain = domain;
            this.stateful = stateful;
            this.allowedServices = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(services)));
        }
    }

    private static final Set<String> ALLOWED_HVAC_MODES = new HashSet<>(Arrays.asList(
            "cool", "dry", "fan_only", "heat"
    ));

    private static final Map<String, AllowedEntity> WHITELIST = new LinkedHashMap<>();

    static {
        // === Codex Audited 21 Core Whitelist Entities ===
        // Lights (4)
        add("light.example_bath1_light", "4楼浴室", "面板灯", "light", true, "light.turn_on", "light.turn_off");
        add("light.example_bath2_light", "5楼浴室", "5楼浴灯", "light", true, "light.turn_on", "light.turn_off");
        add("light.example_hallway_light", "5楼过道", "过道灯", "light", true, "light.turn_on", "light.turn_off");
        add("light.example_bedroom_strip", "洲房", "灯带", "light", true, "light.turn_on", "light.turn_off");

        // Switches (10 core + 2 user-enabled bedroom lights: 主人房小灯, 莜灯)
        add("switch.example_master_main", "主人房", "主灯", "switch", true, "switch.turn_on", "switch.turn_off");
        add("switch.example_master_small", "主人房", "小灯", "switch", true, "switch.turn_on", "switch.turn_off");
        add("switch.example_kitchen_light1", "厨房", "1号灯", "switch", true, "switch.turn_on", "switch.turn_off");
        add("switch.example_kitchen_light2", "厨房", "2号灯", "switch", true, "switch.turn_on", "switch.turn_off");
        add("switch.example_kitchen_fan", "厨房", "排气扇", "switch", true, "switch.turn_on", "switch.turn_off");
        add("switch.example_living_main", "客厅", "大灯", "switch", true, "switch.turn_on", "switch.turn_off");
        add("switch.example_living_mid", "客厅", "中灯", "switch", true, "switch.turn_on", "switch.turn_off");
        add("switch.example_living_small", "客厅", "小灯", "switch", true, "switch.turn_on", "switch.turn_off");
        add("switch.example_room1_light", "洲房", "大灯", "switch", true, "switch.turn_on", "switch.turn_off");
        add("switch.example_room2_light", "莜房", "莜灯", "switch", true, "switch.turn_on", "switch.turn_off");
        add("switch.example_dining_light", "餐厅", "厅灯", "switch", true, "switch.turn_on", "switch.turn_off");
        add("switch.example_sign_light", "餐厅", "招牌灯", "switch", true, "switch.turn_on", "switch.turn_off");

        // Climates (3 smart ACs)
        add("climate.example_master_ac", "主人房", "主人房空调", "climate", true,
                "climate.turn_on", "climate.turn_off", "climate.set_temperature", "climate.set_hvac_mode");
        add("climate.example_room1_ac", "茵房", "茵空调", "climate", true,
                "climate.turn_on", "climate.turn_off", "climate.set_temperature", "climate.set_hvac_mode");
        add("climate.example_room2_ac", "莜房", "莜空调", "climate", true,
                "climate.turn_on", "climate.turn_off", "climate.set_temperature", "climate.set_hvac_mode");

        // Media Players (4 core + 1 user-enabled 莜音箱)
        add("media_player.example_speaker_1", "主人房", "芳音箱", "media_player", true,
                "media_player.media_play", "media_player.media_pause", "media_player.media_next_track",
                "media_player.media_previous_track", "media_player.volume_set");
        add("media_player.example_speaker_2", "客厅", "厅音箱", "media_player", true,
                "media_player.media_play", "media_player.media_pause", "media_player.media_next_track",
                "media_player.media_previous_track", "media_player.volume_set");
        add("media_player.example_speaker_3", "茵房", "茵音音箱", "media_player", true,
                "media_player.media_play", "media_player.media_pause", "media_player.media_next_track",
                "media_player.media_previous_track", "media_player.volume_set");
        add("media_player.example_speaker_4", "莜房", "莜音箱", "media_player", true,
                "media_player.media_play", "media_player.media_pause", "media_player.media_next_track",
                "media_player.media_previous_track", "media_player.volume_set");
        add("media_player.example_speaker_5", "餐厅", "餐厅小爱音箱", "media_player", true,
                "media_player.media_play", "media_player.media_pause", "media_player.media_next_track",
                "media_player.media_previous_track", "media_player.volume_set");

        // User-enabled IR AC & TV buttons (safe stateless IR commands)
        addIrAc("EXAMPLE_IR_AC_1", "客厅", "厅空调");
        addIrAc("EXAMPLE_IR_AC_2", "餐厅", "店空调");
        addIrTv("EXAMPLE_IR_TV_1", "客厅", "客厅电视");
        addIrTv("EXAMPLE_IR_TV_2", "餐厅", "小米电视");
        addIrTv("EXAMPLE_IR_TV_3", "餐厅", "康佳电视");
    }

    private static void add(String eid, String area, String name, String domain, boolean stateful, String... services) {
        WHITELIST.put(eid, new AllowedEntity(eid, area, name, domain, stateful, services));
    }

    private static void addIrAc(String irId, String area, String name) {
        String p = "button.miir_cn_ir_" + irId + "_ir02_";
        add(p + "turn_on_a_2_6", area, name + "开机", "button", false, "button.press");
        add(p + "turn_off_a_2_5", area, name + "关机", "button", false, "button.press");
        add(p + "temperature_up_a_2_4", area, name + "温度+", "button", false, "button.press");
        add(p + "temperature_down_a_2_3", area, name + "温度-", "button", false, "button.press");
        add(p + "fan_speed_up_a_2_2", area, name + "风速+", "button", false, "button.press");
        add(p + "fan_speed_down_a_2_1", area, name + "风速-", "button", false, "button.press");
    }

    private static void addIrTv(String irId, String area, String name) {
        String p = "button.miir_cn_ir_" + irId + "_ir01_";
        add(p + "turn_on_a_2_5", area, name + "开机", "button", false, "button.press");
        add(p + "turn_off_a_2_6", area, name + "关机", "button", false, "button.press");
        add(p + "volume_up_a_2_4", area, name + "音量+", "button", false, "button.press");
        add(p + "volume_down_a_2_3", area, name + "音量-", "button", false, "button.press");
        add(p + "mute_on_a_2_7", area, name + "静音", "button", false, "button.press");
        add(p + "mute_off_a_2_8", area, name + "取消静音", "button", false, "button.press");
        add(p + "channel_up_a_2_2", area, name + "频道+", "button", false, "button.press");
        add(p + "channel_down_a_2_1", area, name + "频道-", "button", false, "button.press");
        add(p + "input_source_switch_a_2_9", area, name + "切信源", "button", false, "button.press");
    }

    private HomeAssistantClient() {}

    /** Compact prompt directory so Gemini instantly knows every safe room & entity_id without extra roundtrips. */
    public static String buildCompactPromptDirectory() {
        StringBuilder sb = new StringBuilder();
        sb.append("允许控制的米家白名单（仅限以下设备，禁止操作炉具/冰箱/电球阀/摄像头/门锁）：\n");
        sb.append("- 4楼浴室: 面板灯=light.example_bath1_light\n");
        sb.append("- 5楼浴室: 5楼浴灯=light.example_bath2_light\n");
        sb.append("- 5楼过道: 过道灯=light.example_hallway_light\n");
        sb.append("- 主人房: 主灯=switch.example_master_main, 小灯=switch.example_master_small, 空调=climate.example_master_ac, 芳音箱=media_player.example_speaker_1\n");
        sb.append("- 客厅: 大灯=switch.example_living_main, 中灯=switch.example_living_mid, 小灯=switch.example_living_small, 厅音箱=media_player.example_speaker_2, 红外厅空调(button.miir_cn_ir_EXAMPLE_IR_AC_1_ir02_*), 红外客厅电视(button.miir_cn_ir_EXAMPLE_IR_TV_1_ir01_*)\n");
        sb.append("- 厨房: 1号灯=switch.example_kitchen_light1, 2号灯=switch.example_kitchen_light2, 排气扇=switch.example_kitchen_fan\n");
        sb.append("- 洲房: 大灯=switch.example_room1_light, 灯带=light.example_bedroom_strip\n");
        sb.append("- 茵房: 茵空调=climate.example_room1_ac, 茵音音箱=media_player.example_speaker_3\n");
        sb.append("- 莜房: 莜灯=switch.example_room2_light, 莜空调=climate.example_room2_ac, 莜音箱=media_player.example_speaker_4\n");
        sb.append("- 餐厅(店里): 厅灯=switch.example_dining_light, 招牌灯=switch.example_sign_light, 餐厅小爱音箱=media_player.example_speaker_5, 红外店空调(button.miir_cn_ir_EXAMPLE_IR_AC_2_ir02_*), 红外小米电视/康佳电视\n");
        sb.append("注意：大灯(客厅/洲房)、小灯(客厅/主人房)、空调/电视有重名时若用户没说房间先简短追问确认；需要查实时开关状态或红外按钮准确ID时调用 ha_inspect_home。");
        return sb.toString();
    }

    public static String testConnection(Context ctx) {
        String token = Prefs.getHaToken(ctx);
        if (token.isEmpty()) {
            return "未配置 Home Assistant Token（请在下方填写长期访问令牌）";
        }
        try {
            long t0 = System.currentTimeMillis();
            String apiResp = requestWithFallback(ctx, "GET", "/api/", null);
            String statesResp = requestWithFallback(ctx, "GET", "/api/states", null);
            long dt = System.currentTimeMillis() - t0;
            JSONArray arr = new JSONArray(statesResp);
            int onlineStateful = 0;
            int totalStateful = 0;
            for (AllowedEntity e : WHITELIST.values()) {
                if (e.stateful) totalStateful++;
            }
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String eid = o.optString("entity_id", "");
                AllowedEntity ae = WHITELIST.get(eid);
                if (ae != null && ae.stateful) {
                    String st = o.optString("state", "unavailable");
                    if (!"unavailable".equals(st) && !"unknown".equals(st)) {
                        onlineStateful++;
                    }
                }
            }
            return "✅ HA 只读联调通过 (" + dt + "ms)！白名单核心设备在线 " + onlineStateful + "/" + totalStateful
                    + "（含红外快捷指令共 " + WHITELIST.size() + " 项 · 已锁死其余非白名单实体）";
        } catch (Throwable t) {
            return "❌ HA 连接失败: " + t.getMessage();
        }
    }

    /** Read-only inspection strictly filtered to whitelisted entities. */
    public static JSONObject inspectHome(Context ctx, String areaOrKeyword, boolean onlyOn, boolean includeIrButtons) {
        JSONObject out = new JSONObject();
        try {
            if (Prefs.getHaToken(ctx).isEmpty()) {
                out.put("status", "unconfigured");
                out.put("message", "尚未配置 Home Assistant Token");
                return out;
            }
            String raw = requestWithFallback(ctx, "GET", "/api/states", null);
            JSONArray all = new JSONArray(raw);
            Map<String, JSONObject> liveMap = new LinkedHashMap<>();
            for (int i = 0; i < all.length(); i++) {
                JSONObject o = all.optJSONObject(i);
                if (o != null) {
                    String eid = o.optString("entity_id", "");
                    if (WHITELIST.containsKey(eid)) {
                        liveMap.put(eid, o);
                    }
                }
            }

            String kw = areaOrKeyword != null ? areaOrKeyword.trim().toLowerCase(Locale.ROOT) : "";
            JSONArray items = new JSONArray();
            for (AllowedEntity ae : WHITELIST.values()) {
                if (!ae.stateful && !includeIrButtons && kw.isEmpty()) continue;
                if (!kw.isEmpty()) {
                    String hay = (ae.area + " " + ae.name + " " + ae.domain + " " + ae.entityId).toLowerCase(Locale.ROOT);
                    if (!hay.contains(kw)) continue;
                }
                JSONObject live = liveMap.get(ae.entityId);
                String state = live != null ? live.optString("state", "unknown") : "missing";
                if (onlyOn) {
                    boolean active = "on".equalsIgnoreCase(state)
                            || "playing".equalsIgnoreCase(state)
                            || ("climate".equals(ae.domain) && !"off".equalsIgnoreCase(state)
                                && !"unavailable".equalsIgnoreCase(state) && !"unknown".equalsIgnoreCase(state));
                    if (!active) continue;
                }
                JSONObject item = new JSONObject();
                item.put("entity_id", ae.entityId);
                item.put("area", ae.area);
                item.put("name", ae.name);
                item.put("domain", ae.domain);
                item.put("state", state);
                if (live != null) {
                    JSONObject attrs = live.optJSONObject("attributes");
                    if (attrs != null) {
                        if (attrs.has("temperature")) item.put("target_temp", attrs.opt("temperature"));
                        if (attrs.has("current_temperature")) item.put("current_temp", attrs.opt("current_temperature"));
                        if (attrs.has("volume_level")) item.put("volume", attrs.opt("volume_level"));
                    }
                }
                items.put(item);
            }
            out.put("status", "ok");
            out.put("count", items.length());
            out.put("devices", items);
        } catch (Throwable t) {
            try {
                out.put("status", "error");
                out.put("message", t.getMessage());
            } catch (Throwable ignored) {}
        }
        return out;
    }

    /** Strictly whitelisted single-entity control with pre-check and post-read verification. */
    public static JSONObject controlDevice(Context ctx, String entityId, String action, JSONObject extraParams) {
        JSONObject out = new JSONObject();
        try {
            if (Prefs.getHaToken(ctx).isEmpty()) {
                out.put("status", "unconfigured");
                out.put("message", "尚未配置 Home Assistant Token");
                return out;
            }
            if (entityId == null || !WHITELIST.containsKey(entityId.trim())) {
                out.put("status", "blocked");
                out.put("message", "该实体不在安全白名单中，禁止语音控制（已拦截非白名单/炉具/冰箱/摄像头/阀门等设备）。");
                return out;
            }
            AllowedEntity ae = WHITELIST.get(entityId.trim());
            String svc = action != null ? action.trim().toLowerCase(Locale.ROOT) : "";
            if (svc.contains(".")) {
                svc = svc.substring(svc.indexOf('.') + 1);
            }
            if (svc.isEmpty()) {
                svc = "button".equals(ae.domain) ? "press" : "turn_on";
            }
            String fullService = ae.domain + "." + svc;
            if (!ae.allowedServices.contains(fullService)) {
                out.put("status", "blocked");
                out.put("message", "实体 " + ae.area + ae.name + " 不允许调用服务 " + fullService
                        + "，允许服务: " + ae.allowedServices);
                return out;
            }

            // Pre-check current state for stateful devices
            String beforeState = "button";
            if (ae.stateful) {
                JSONObject cur = new JSONObject(requestWithFallback(ctx, "GET", "/api/states/" + ae.entityId, null));
                beforeState = cur.optString("state", "unknown");
                if ("unavailable".equalsIgnoreCase(beforeState) || "unknown".equalsIgnoreCase(beforeState)) {
                    out.put("status", "unavailable");
                    out.put("message", ae.area + ae.name + " 当前离线或状态未知（" + beforeState + "），已拒绝发送控制指令。");
                    return out;
                }
                // Policy: Do not implicitly power on a climate entity via set_temperature while off
                if ("climate.set_temperature".equals(fullService) && "off".equalsIgnoreCase(beforeState)) {
                    out.put("status", "rejected");
                    out.put("message", ae.area + ae.name + " 目前处于关机状态，按安全策略请先调用 climate.turn_on 开机后再调温。");
                    return out;
                }
            }

            // Validate parameters per device policy
            JSONObject body = new JSONObject();
            body.put("entity_id", ae.entityId);
            if ("climate.set_temperature".equals(fullService)) {
                if (extraParams == null || !extraParams.has("temperature")) {
                    out.put("status", "error");
                    out.put("message", "请提供 16–31 之间的目标温度");
                    return out;
                }
                double temp = extraParams.optDouble("temperature", -1);
                if (temp < 16.0 || temp > 31.0) {
                    out.put("status", "rejected");
                    out.put("message", "温度超出安全允许范围（16–31°C）");
                    return out;
                }
                body.put("temperature", Math.round(temp * 2.0) / 2.0);
            } else if ("climate.set_hvac_mode".equals(fullService)) {
                String mode = extraParams != null ? extraParams.optString("hvac_mode", "").trim().toLowerCase(Locale.ROOT) : "";
                if (!ALLOWED_HVAC_MODES.contains(mode)) {
                    out.put("status", "rejected");
                    out.put("message", "不支持的空调模式（仅允许 cool/dry/fan_only/heat；关机请用 turn_off）");
                    return out;
                }
                body.put("hvac_mode", mode);
            } else if ("media_player.volume_set".equals(fullService)) {
                if (extraParams == null || !extraParams.has("volume_level")) {
                    out.put("status", "error");
                    out.put("message", "请提供 0.0–1.0 之间的 volume_level");
                    return out;
                }
                double vol = extraParams.optDouble("volume_level", -1);
                if (vol > 1.0 && vol <= 100.0) vol = vol / 100.0;
                if (vol < 0.0 || vol > 1.0) {
                    out.put("status", "rejected");
                    out.put("message", "音量必须在 0.0–1.0 之间");
                    return out;
                }
                body.put("volume_level", vol);
            }

            long t0 = System.currentTimeMillis();
            requestWithFallback(ctx, "POST", "/api/services/" + ae.domain + "/" + svc, body.toString());
            long latency = System.currentTimeMillis() - t0;

            String afterState = "sent";
            if (ae.stateful) {
                try {
                    Thread.sleep(220);
                    JSONObject after = new JSONObject(requestWithFallback(ctx, "GET", "/api/states/" + ae.entityId, null));
                    afterState = after.optString("state", "unknown");
                } catch (Throwable ignored) {}
            }

            out.put("status", "ok");
            out.put("device", ae.area + ae.name);
            out.put("service", fullService);
            out.put("before_state", beforeState);
            out.put("after_state", afterState);
            out.put("latency_ms", latency);
        } catch (Throwable t) {
            try {
                out.put("status", "error");
                out.put("message", t.getMessage());
            } catch (Throwable ignored) {}
        }
        return out;
    }

    private static String requestWithFallback(Context ctx, String method, String path, String jsonBody) throws Exception {
        String primary = Prefs.getHaUrl(ctx);
        String fallback = Prefs.getHaFallbackUrl(ctx);
        String token = Prefs.getHaToken(ctx);

        Exception firstErr = null;
        if (!primary.isEmpty()) {
            try {
                return doHttp(primary + path, method, token, jsonBody, 3200, 5500);
            } catch (Exception e) {
                firstErr = e;
                Log.w(TAG, "Primary HA failed (" + primary + "): " + e.getMessage());
            }
        }
        if (!fallback.isEmpty() && !fallback.equals(primary)) {
            try {
                // Fast 1.5s timeout on LAN fallback so external 192.168.31.x Wi-Fi networks never stall
                return doHttp(fallback + path, method, token, jsonBody, 1500, 3500);
            } catch (Exception e) {
                Log.w(TAG, "Fallback HA failed (" + fallback + "): " + e.getMessage());
                if (firstErr != null) {
                    throw new Exception("Tailscale主址与内网备用均不可达: " + firstErr.getMessage());
                }
                throw e;
            }
        }
        throw firstErr != null ? firstErr : new Exception("Home Assistant 地址未配置");
    }

    private static String doHttp(String fullUrl, String method, String token, String jsonBody,
                                 int connectMs, int readMs) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(fullUrl);
            conn = (HttpURLConnection) u.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectMs);
            conn.setReadTimeout(readMs);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json");

            if (jsonBody != null && ("POST".equals(method) || "PUT".equals(method))) {
                conn.setDoOutput(true);
                byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }

            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (is != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
            }
            if (code < 200 || code >= 300) {
                throw new Exception("HTTP " + code + ": " + sb);
            }
            return sb.toString();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
