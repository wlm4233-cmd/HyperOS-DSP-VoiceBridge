package com.mwl.dspwake;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.AlarmClock;
import android.provider.ContactsContract;
import android.util.Log;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Full local Android + Home Assistant Function Calling toolkit for Gemini Live:
 * - Strict whitelisted Mi Home inspection & control
 * - Direct voice text input into WeChat / any focused app field (never auto-sends)
 * - Silent on-demand screen vision
 * - Phone hardware shortcuts (flashlight, media play/pause/next/prev, media volume)
 * - Local encrypted personal notes/memory
 * - Clipboard copy, Alipay pay code / WeChat scan shortcuts
 * - App launch, contacts calling, Amap navigation, alarms/timers, device info, Google Search
 */
public final class AssistantTools {
    private static final String TAG = "DspLiveTools";
    private static final Handler sMain = new Handler(Looper.getMainLooper());

    public interface HostActions {
        void onToolStatusBadge(String badgeText);
        boolean onCaptureAndSendScreen();
        void onRequestCloseAssistant();
    }

    private static final Map<String, String[]> COMMON_ALIASES = new HashMap<>();
    static {
        COMMON_ALIASES.put("微信", new String[]{"wechat", "com.tencent.mm"});
        COMMON_ALIASES.put("wechat", new String[]{"微信", "com.tencent.mm"});
        COMMON_ALIASES.put("高德", new String[]{"高德地图", "amap", "com.autonavi.minimap"});
        COMMON_ALIASES.put("导航", new String[]{"高德地图", "百度地图", "com.autonavi.minimap"});
        COMMON_ALIASES.put("支付宝", new String[]{"alipay", "com.eg.android.AlipayGphone"});
        COMMON_ALIASES.put("b站", new String[]{"哔哩哔哩", "bilibili", "tv.danmaku.bili"});
        COMMON_ALIASES.put("哔哩哔哩", new String[]{"b站", "bilibili", "tv.danmaku.bili"});
        COMMON_ALIASES.put("抖音", new String[]{"douyin", "com.ss.android.ugc.aweme"});
        COMMON_ALIASES.put("小红书", new String[]{"xhs", "com.xingin.xhs"});
        COMMON_ALIASES.put("淘宝", new String[]{"taobao", "com.taobao.taobao"});
        COMMON_ALIASES.put("拼多多", new String[]{"pdd", "pinduoduo", "com.xunmeng.pinduoduo"});
        COMMON_ALIASES.put("京东", new String[]{"jd", "com.jingdong.app.mall"});
        COMMON_ALIASES.put("美团", new String[]{"meituan", "com.sankuai.meituan"});
        COMMON_ALIASES.put("网易云", new String[]{"网易云音乐", "com.netease.cloudmusic"});
        COMMON_ALIASES.put("qq音乐", new String[]{"com.tencent.qqmusic"});
        COMMON_ALIASES.put("米家", new String[]{"mijia", "com.xiaomi.smarthome"});
        COMMON_ALIASES.put("设置", new String[]{"settings", "com.android.settings"});
        COMMON_ALIASES.put("相册", new String[]{"gallery", "com.miui.gallery"});
        COMMON_ALIASES.put("相机", new String[]{"camera", "com.android.camera"});
        COMMON_ALIASES.put("chatgpt", new String[]{"gpt", "com.openai.chatgpt"});
        COMMON_ALIASES.put("gemini", new String[]{"com.google.android.apps.bard"});
        COMMON_ALIASES.put("youtube", new String[]{"油管", "com.google.android.youtube"});
    }

    private AssistantTools() {}

    public static JSONArray buildToolDeclarations() throws Exception {
        JSONArray tools = new JSONArray();

        JSONObject searchTool = new JSONObject();
        searchTool.put("googleSearch", new JSONObject());
        tools.put(searchTool);

        JSONArray decls = new JSONArray();

        // 1. Home Assistant strict whitelist inspection
        decls.put(fn("ha_inspect_home",
                "只读查询家里白名单米家设备的实时状态（比如查哪些灯和空调开着、招牌灯关了没、某房间温度或红外遥控按钮ID）。",
                props(
                        prop("area_or_keyword", "STRING", "可选房间或设备关键词，如 客厅、主人房、餐厅、招牌灯、空调、电视；留空查全屋主要设备"),
                        prop("only_on", "BOOLEAN", "可选：true 时只返回当前处于开启/运行状态的设备"),
                        prop("include_ir_buttons", "BOOLEAN", "可选：true 时包含客厅厅空调、店空调、电视的红外按钮 entity_id")
                ),
                new String[]{}));

        // 2. Home Assistant strict whitelist control
        decls.put(fn("ha_control_device",
                "控制家里白名单内的单个米家设备（灯光/开关/空调/音箱/红外空调与电视按钮）。不支持炉具/冰箱/电球阀/摄像头。操作多盏灯时逐个调用。",
                props(
                        prop("entity_id", "STRING", "白名单中的准确 entity_id"),
                        prop("action", "STRING", "服务名：turn_on, turn_off, set_temperature, set_hvac_mode, media_play, media_pause, media_next_track, media_previous_track, volume_set, press"),
                        prop("temperature", "NUMBER", "可选：空调目标温度 16-31"),
                        prop("hvac_mode", "STRING", "可选：空调模式 cool/dry/fan_only/heat"),
                        prop("volume_level", "NUMBER", "可选：音箱音量 0.0-1.0 或 0-100")
                ),
                new String[]{"entity_id", "action"}));

        // 3. Direct voice typing into WeChat / any focused app input box (never clicks Send)
        decls.put(fn("input_text_on_screen",
                "把文字直接填入当前手机界面焦点所在的输入框（如微信聊天输入框、备忘录、搜索栏）。默认只填入绝不自动发送。支持追加、替换或清空。",
                props(
                        prop("text", "STRING", "要填入输入框的完整规范文字（带标点）"),
                        prop("mode", "STRING", "append（默认追加到现有文字后）、replace（替换整段）或 clear（清空输入框）")
                ),
                new String[]{"text"}));

        // 4. Silent on-demand screen vision
        decls.put(fn("look_at_screen",
                "静默截取当前手机屏幕发给你看。当用户说看看我屏幕、帮我翻译、看看他发了什么、帮我看看怎么回复时调用。",
                props(prop("reason", "STRING", "看屏目的")),
                new String[]{}));

        // 5. Phone hardware shortcuts (flashlight, media playback, media volume)
        decls.put(fn("device_control",
                "控制手机本机硬件快捷功能：开关手电筒、控制音乐播放/暂停/切歌、调节手机媒体音量。",
                props(
                        prop("action", "STRING", "flashlight_on, flashlight_off, media_play_pause, media_next, media_prev, volume_up, volume_down, volume_set"),
                        prop("volume_percent", "INTEGER", "可选：volume_set 时的目标音量百分比 0-100")
                ),
                new String[]{"action"}));

        // 6. Local encrypted personal notes & memory
        decls.put(fn("manage_notes",
                "管理保存在手机本地的个人备忘录和长期记忆（如家庭/店里地址、购物清单、车牌号、常用习惯）。",
                props(
                        prop("action", "STRING", "add（新增一条）、list（查看全部）或 delete（按序号删除，1开始）"),
                        prop("content", "STRING", "add 时要记住的内容"),
                        prop("index", "INTEGER", "delete 时要删除的条目序号（从1开始）")
                ),
                new String[]{"action"}));

        // 7. Copy text to clipboard
        decls.put(fn("copy_to_clipboard",
                "把指定文本、地址、电话、翻译或文案复制到手机系统剪贴板，方便用户去任意地方粘贴。",
                props(prop("text", "STRING", "要复制的文字内容")),
                new String[]{"text"}));

        // 8. High-frequency quick shortcuts (Alipay pay code / WeChat scan)
        decls.put(fn("open_shortcut",
                "一键直达常用快捷入口：alipay_pay（支付宝付款码）、wechat_scan（微信扫一扫）。",
                props(prop("target", "STRING", "alipay_pay 或 wechat_scan")),
                new String[]{"target"}));

        // 9. Open app
        decls.put(fn("open_app",
                "打开手机上已安装的任意应用（如微信、高德地图、支付宝、B站、抖音、米家、设置等）。",
                props(prop("app_name", "STRING", "应用名称")),
                new String[]{"app_name"}));

        // 10. Phone call
        decls.put(fn("make_phone_call",
                "查找通讯录联系人或直接拨打电话号码。",
                props(prop("target", "STRING", "联系人姓名或电话号码")),
                new String[]{"target"}));

        // 11. Amap navigation
        decls.put(fn("navigate_to",
                "拉起高德地图导航到指定目的地（如用户说回家或回店里，可先结合本地记忆里的地址填入）。",
                props(prop("destination", "STRING", "目的地名称或详细地址")),
                new String[]{"destination"}));

        // 12. Alarm / Timer
        decls.put(fn("set_alarm_or_timer",
                "设置闹钟或倒计时。",
                props(
                        prop("mode", "STRING", "alarm 或 timer"),
                        prop("hour", "INTEGER", "闹钟小时 0-23"),
                        prop("minute", "INTEGER", "闹钟分钟 0-59"),
                        prop("seconds", "INTEGER", "倒计时秒数"),
                        prop("label", "STRING", "备注标签")
                ),
                new String[]{"mode"}));

        // 13. Device info
        decls.put(fn("get_device_info",
                "获取当前准确的日期时间、星期几及手机电量。",
                new JSONObject(),
                new String[]{}));

        // 14. In-app direct search (Taobao / Pinduoduo / JD / Douyin / Amap / current foreground app)
        decls.put(fn("search_in_app",
                "在淘宝、拼多多、京东、抖音、高德或当前已打开的购物/视频App里直接搜索商品或内容并直达结果页（无需输入框）。用户说「淘宝搜指纹锁」「拼多多搜一下XX」或在淘宝/拼多多页面说「帮我搜一下指纹锁」时必须立刻调用此工具。",
                props(
                        prop("keyword", "STRING", "要搜索的商品或关键词，例如 指纹锁"),
                        prop("app_name", "STRING", "可选：淘宝、拼多多、京东、抖音、高德、美团、小红书、B站；若用户已在某App内直接说「帮我搜XX」，可留空自动识别当前App")
                ),
                new String[]{"keyword"}));

        // 15. Voice-triggered graceful close/exit of the entire floating assistant
        decls.put(fn("close_assistant",
                "彻底关闭并退出当前语音助手浮窗。当用户说「退出」「退出吧」「你退出吧」「退下」「下线」「再见」「拜拜」「好了不用了」「没事了」等告别指令时立刻调用。",
                new JSONObject(),
                new String[]{}));

        JSONObject fnContainer = new JSONObject();
        fnContainer.put("functionDeclarations", decls);
        tools.put(fnContainer);
        return tools;
    }

    public static JSONObject executeTool(Context ctx, String name, JSONObject args, HostActions host) {
        if (args == null) args = new JSONObject();
        Log.i(TAG, "Executing tool: " + name + " args=" + args);
        try {
            switch (name) {
                case "ha_inspect_home":
                    host.onToolStatusBadge("查询家里设备状态...");
                    return HomeAssistantClient.inspectHome(
                            ctx,
                            args.optString("area_or_keyword", ""),
                            args.optBoolean("only_on", false),
                            args.optBoolean("include_ir_buttons", false));
                case "ha_control_device":
                    return execHaControl(ctx, args, host);
                case "input_text_on_screen":
                    return execInputText(args, host);
                case "look_at_screen":
                    return execLookAtScreen(host);
                case "device_control":
                    return execDeviceControl(ctx, args, host);
                case "manage_notes":
                    return execManageNotes(ctx, args, host);
                case "copy_to_clipboard":
                    return execCopyClipboard(ctx, args.optString("text", ""), host);
                case "open_shortcut":
                    return execOpenShortcut(ctx, args.optString("target", ""), host);
                case "open_app":
                    return execOpenApp(ctx, args.optString("app_name", ""), host);
                case "make_phone_call":
                    return execPhoneCall(ctx, args.optString("target", ""), host);
                case "navigate_to":
                    return execNavigate(ctx, args.optString("destination", ""), host);
                case "set_alarm_or_timer":
                    return execAlarmOrTimer(ctx, args, host);
                case "get_device_info":
                    return execDeviceInfo(ctx);
                case "search_in_app":
                    return execSearchInApp(ctx, args.optString("app_name", ""), args.optString("keyword", ""), host);
                case "close_assistant":
                    host.onToolStatusBadge("再见");
                    host.onRequestCloseAssistant();
                    JSONObject bye = new JSONObject();
                    bye.put("status", "ok");
                    bye.put("message", "已触发关闭界面，回复两个字「好的」或保持安静即可。");
                    return bye;
                default:
                    JSONObject err = new JSONObject();
                    err.put("status", "error");
                    err.put("message", "Unknown tool: " + name);
                    return err;
            }
        } catch (Throwable t) {
            Log.e(TAG, "Tool error: " + name, t);
            JSONObject err = new JSONObject();
            try {
                err.put("status", "error");
                err.put("message", t.getMessage());
            } catch (Throwable ignored) {}
            return err;
        }
    }

    private static JSONObject execHaControl(Context ctx, JSONObject args, HostActions host) throws Exception {
        String eid = args.optString("entity_id", "");
        String action = args.optString("action", "");
        host.onToolStatusBadge("控制米家设备...");
        JSONObject extra = new JSONObject();
        if (args.has("temperature")) extra.put("temperature", args.optDouble("temperature"));
        if (args.has("hvac_mode") && !args.optString("hvac_mode").isEmpty()) {
            extra.put("hvac_mode", args.optString("hvac_mode"));
        }
        if (args.has("volume_level")) extra.put("volume_level", args.optDouble("volume_level"));
        return HomeAssistantClient.controlDevice(ctx, eid, action, extra);
    }

    private static JSONObject execInputText(JSONObject args, HostActions host) throws Exception {
        String text = args.optString("text", "");
        String mode = args.optString("mode", "append");
        host.onToolStatusBadge("clear".equalsIgnoreCase(mode) ? "清空输入框..." : "正在写入输入框...");
        String r = DspBridgeAccessibilityService.inputTextToFocusedField(text, mode);
        JSONObject res = new JSONObject();
        if (r != null && r.startsWith("OK:")) {
            res.put("status", "ok");
            res.put("current_field_text", r.substring(3));
            res.put("note", "已填入输入框，未自动发送。");
        } else if (r != null && r.startsWith("CLIPBOARD:")) {
            String copied = r.substring(10);
            String preview = copied.length() > 14 ? (copied.substring(0, 14) + "…") : copied;
            host.onToolStatusBadge("📋 已复制「" + preview + "」点输入法秒贴");
            res.put("status", "copied_to_clipboard");
            res.put("copied_text", copied);
            res.put("note", "微信/WorkBuddy 屏蔽了无障碍直接填字，已自动复制到剪贴板，请简短告诉用户点一下输入法候选条即可粘贴上框。");
        } else {
            res.put("status", "error");
            res.put("message", r != null && r.startsWith("ERROR:") ? r.substring(6) : "写入失败");
        }
        return res;
    }

    private static JSONObject execLookAtScreen(HostActions host) throws Exception {
        host.onToolStatusBadge("正在查看屏幕...");
        boolean ok = host.onCaptureAndSendScreen();
        JSONObject res = new JSONObject();
        if (ok) {
            res.put("status", "ok");
            res.put("message", "已将当前手机屏幕画面发到视频流，请根据画面直接回答用户。");
        } else {
            res.put("status", "error");
            res.put("message", "截屏失败，请检查无障碍服务状态。");
        }
        return res;
    }

    private static JSONObject execDeviceControl(Context ctx, JSONObject args, HostActions host) throws Exception {
        String act = args.optString("action", "").trim().toLowerCase(Locale.ROOT);
        JSONObject res = new JSONObject();
        if ("flashlight_on".equals(act) || "flashlight_off".equals(act)) {
            boolean on = "flashlight_on".equals(act);
            host.onToolStatusBadge(on ? "打开手电筒" : "关闭手电筒");
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) throw new Exception("无法获取相机服务");
            String backCam = null;
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(id);
                Boolean hasFlash = cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer lens = cc.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(hasFlash) && lens != null && lens == CameraCharacteristics.LENS_FACING_BACK) {
                    backCam = id;
                    break;
                }
            }
            if (backCam == null) throw new Exception("未找到后置闪光灯");
            cm.setTorchMode(backCam, on);
            res.put("status", "ok");
            res.put("flashlight", on ? "on" : "off");
            return res;
        }

        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) throw new Exception("无法获取音频服务");

        if ("media_play_pause".equals(act) || "media_next".equals(act) || "media_prev".equals(act)) {
            int keyCode = "media_next".equals(act) ? KeyEvent.KEYCODE_MEDIA_NEXT
                    : ("media_prev".equals(act) ? KeyEvent.KEYCODE_MEDIA_PREVIOUS : KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
            host.onToolStatusBadge("media_next".equals(act) ? "下一首" : ("media_prev".equals(act) ? "上一首" : "播放/暂停"));
            long now = SystemClock.uptimeMillis();
            am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
            am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
            res.put("status", "ok");
            res.put("action", act);
            return res;
        }

        if ("volume_up".equals(act) || "volume_down".equals(act) || "volume_set".equals(act)) {
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int target;
            if ("volume_set".equals(act)) {
                int pct = Math.max(0, Math.min(100, args.optInt("volume_percent", 50)));
                target = Math.round(max * pct / 100f);
            } else if ("volume_up".equals(act)) {
                target = Math.min(max, cur + Math.max(1, max / 8));
            } else {
                target = Math.max(0, cur - Math.max(1, max / 8));
            }
            host.onToolStatusBadge("调节媒体音量");
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI);
            res.put("status", "ok");
            res.put("media_volume_percent", Math.round(target * 100f / Math.max(1, max)));
            return res;
        }

        res.put("status", "error");
        res.put("message", "不支持的设备动作: " + act);
        return res;
    }

    private static JSONObject execManageNotes(Context ctx, JSONObject args, HostActions host) throws Exception {
        String act = args.optString("action", "list").trim().toLowerCase(Locale.ROOT);
        List<String> notes = Prefs.getNotes(ctx);
        JSONObject res = new JSONObject();

        if ("add".equals(act)) {
            String content = args.optString("content", "").trim();
            if (content.isEmpty()) {
                res.put("status", "error");
                res.put("message", "备忘内容不能为空");
                return res;
            }
            host.onToolStatusBadge("已记住一条备忘");
            notes.add(0, content);
            Prefs.saveNotes(ctx, notes);
            res.put("status", "ok");
            res.put("saved", content);
            res.put("total", notes.size());
        } else if ("delete".equals(act)) {
            int idx = args.optInt("index", -1) - 1;
            if (idx < 0 || idx >= notes.size()) {
                res.put("status", "error");
                res.put("message", "未找到该序号的备忘（当前共 " + notes.size() + " 条）");
                return res;
            }
            String removed = notes.remove(idx);
            Prefs.saveNotes(ctx, notes);
            host.onToolStatusBadge("已删除备忘");
            res.put("status", "ok");
            res.put("removed", removed);
        } else {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < notes.size(); i++) {
                arr.put((i + 1) + ". " + notes.get(i));
            }
            res.put("status", "ok");
            res.put("count", notes.size());
            res.put("notes", arr);
        }
        return res;
    }

    private static JSONObject execCopyClipboard(Context ctx, String text, HostActions host) throws Exception {
        JSONObject res = new JSONObject();
        if (text == null || text.trim().isEmpty()) {
            res.put("status", "error");
            res.put("message", "没有可复制的内容");
            return res;
        }
        host.onToolStatusBadge("已复制到剪贴板");
        sMain.post(() -> {
            try {
                ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("gemini_voice", text.trim()));
                }
            } catch (Throwable ignored) {}
        });
        res.put("status", "ok");
        res.put("copied_length", text.trim().length());
        return res;
    }

    private static JSONObject execOpenShortcut(Context ctx, String target, HostActions host) throws Exception {
        String t = target != null ? target.trim().toLowerCase(Locale.ROOT) : "";
        JSONObject res = new JSONObject();
        if ("alipay_pay".equals(t)) {
            host.onToolStatusBadge("打开支付宝付款码");
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("alipays://platformapi/startapp?appId=20000056"));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            res.put("status", "ok");
            res.put("opened", "支付宝付款码");
            return res;
        }
        if ("wechat_scan".equals(t)) {
            host.onToolStatusBadge("打开微信扫一扫");
            Intent i = new Intent();
            i.setClassName("com.tencent.mm", "com.tencent.mm.ui.LauncherUI");
            i.putExtra("LauncherUI.From.Scaner.Shortcut", true);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            ctx.startActivity(i);
            res.put("status", "ok");
            res.put("opened", "微信扫一扫");
            return res;
        }
        res.put("status", "error");
        res.put("message", "未知快捷入口: " + target);
        return res;
    }

    private static JSONObject execOpenApp(Context ctx, String appName, HostActions host) throws Exception {
        JSONObject res = new JSONObject();
        String query = appName != null ? appName.trim() : "";
        if (query.isEmpty()) {
            res.put("status", "error");
            res.put("message", "请提供应用名称");
            return res;
        }
        host.onToolStatusBadge("打开 " + query);

        PackageManager pm = ctx.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);

        String qLower = query.toLowerCase(Locale.ROOT);
        String[] aliases = COMMON_ALIASES.get(qLower);

        ResolveInfo exactMatch = null;
        ResolveInfo partialMatch = null;
        for (ResolveInfo ri : apps) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            String label = ri.loadLabel(pm).toString().trim();
            String labelLower = label.toLowerCase(Locale.ROOT);
            String pkgLower = pkg.toLowerCase(Locale.ROOT);

            if (labelLower.equals(qLower) || pkgLower.equals(qLower)) {
                exactMatch = ri;
                break;
            }
            if (aliases != null) {
                for (String a : aliases) {
                    String al = a.toLowerCase(Locale.ROOT);
                    if (labelLower.equals(al) || pkgLower.equals(al)) {
                        exactMatch = ri;
                        break;
                    }
                    if (partialMatch == null && (labelLower.contains(al) || pkgLower.contains(al))) {
                        partialMatch = ri;
                    }
                }
                if (exactMatch != null) break;
            }
            if (partialMatch == null && (labelLower.contains(qLower) || qLower.contains(labelLower))) {
                partialMatch = ri;
            }
        }

        ResolveInfo chosen = exactMatch != null ? exactMatch : partialMatch;
        if (chosen == null) {
            res.put("status", "not_found");
            res.put("message", "手机上未找到应用「" + query + "」");
            return res;
        }
        String pkg = chosen.activityInfo.packageName;
        String label = chosen.loadLabel(pm).toString();
        Intent launch = pm.getLaunchIntentForPackage(pkg);
        if (launch == null) {
            launch = new Intent(Intent.ACTION_MAIN);
            launch.addCategory(Intent.CATEGORY_LAUNCHER);
            launch.setClassName(pkg, chosen.activityInfo.name);
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(launch);

        res.put("status", "ok");
        res.put("opened_app", label);
        return res;
    }

    private static JSONObject execPhoneCall(Context ctx, String target, HostActions host) throws Exception {
        JSONObject res = new JSONObject();
        String q = target != null ? target.trim() : "";
        if (q.isEmpty()) {
            res.put("status", "error");
            res.put("message", "请告诉我联系人姓名或号码");
            return res;
        }
        host.onToolStatusBadge("拨号 · " + q);

        String number = null;
        String matchedName = q;
        String digits = q.replaceAll("[^0-9+*#]", "");
        if (digits.length() >= 3 && digits.length() >= q.length() - 4) {
            number = digits;
        } else if (ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            try (Cursor c = ctx.getContentResolver().query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    new String[]{
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Phone.NUMBER
                    },
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?",
                    new String[]{"%" + q + "%"},
                    null)) {
                if (c != null && c.moveToFirst()) {
                    matchedName = c.getString(0);
                    number = c.getString(1);
                }
            }
        } else {
            res.put("status", "permission_needed");
            res.put("message", "未授予通讯录权限，请直接报电话号码或去设置页授权。");
            return res;
        }

        if (number == null || number.trim().isEmpty()) {
            res.put("status", "not_found");
            res.put("message", "通讯录未找到「" + q + "」");
            return res;
        }

        boolean canDirectCall = ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED;
        Intent intent = new Intent(canDirectCall ? Intent.ACTION_CALL : Intent.ACTION_DIAL,
                Uri.parse("tel:" + Uri.encode(number.trim())));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(intent);

        res.put("status", "ok");
        res.put("contact", matchedName);
        res.put("number", number.trim());
        return res;
    }

    private static JSONObject execNavigate(Context ctx, String destination, HostActions host) throws Exception {
        JSONObject res = new JSONObject();
        String dest = destination != null ? destination.trim() : "";
        if (dest.isEmpty()) {
            res.put("status", "error");
            res.put("message", "请提供目的地");
            return res;
        }
        host.onToolStatusBadge("高德导航 · " + dest);

        Intent amap = new Intent(Intent.ACTION_VIEW,
                Uri.parse("androidamap://poi?sourceApplication=DspWakeBridge&keywords=" + Uri.encode(dest) + "&dev=0"));
        amap.setPackage("com.autonavi.minimap");
        amap.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (amap.resolveActivity(ctx.getPackageManager()) != null) {
            ctx.startActivity(amap);
            res.put("status", "ok");
            res.put("app", "高德地图");
            res.put("destination", dest);
            return res;
        }

        Intent geo = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(dest)));
        geo.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ctx.startActivity(geo);
        res.put("status", "ok");
        res.put("app", "地图");
        res.put("destination", dest);
        return res;
    }

    private static JSONObject execAlarmOrTimer(Context ctx, JSONObject args, HostActions host) throws Exception {
        JSONObject res = new JSONObject();
        String mode = args.optString("mode", "timer").toLowerCase(Locale.ROOT);
        String label = args.optString("label", "语音提醒");
        if ("alarm".equals(mode)) {
            int hour = args.optInt("hour", -1);
            int minute = args.optInt("minute", 0);
            if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
                res.put("status", "error");
                res.put("message", "请提供有效的小时(0-23)和分钟(0-59)");
                return res;
            }
            host.onToolStatusBadge(String.format(Locale.US, "闹钟 %02d:%02d", hour, minute));
            Intent i = new Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            res.put("status", "ok");
            res.put("time", String.format(Locale.US, "%02d:%02d", hour, minute));
        } else {
            int seconds = args.optInt("seconds", 0);
            if (seconds <= 0) {
                res.put("status", "error");
                res.put("message", "请提供大于 0 的秒数");
                return res;
            }
            host.onToolStatusBadge("倒计时 " + seconds + "秒");
            Intent i = new Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            res.put("status", "ok");
            res.put("seconds", seconds);
        }
        return res;
    }

    private static JSONObject execDeviceInfo(Context ctx) throws Exception {
        JSONObject res = new JSONObject();
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss EEEE", Locale.CHINA);
        res.put("datetime", sdf.format(new Date()));
        Intent bat = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (bat != null) {
            int level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int status = bat.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL;
            if (level >= 0 && scale > 0) {
                res.put("battery_percent", Math.round(level * 100f / scale));
                res.put("charging", charging);
            }
        }
        res.put("status", "ok");
        return res;
    }

    private static JSONObject execSearchInApp(Context ctx, String appName, String keyword, HostActions host) throws Exception {
        JSONObject res = new JSONObject();
        String kw = keyword != null ? keyword.trim() : "";
        if (kw.isEmpty()) {
            res.put("status", "error");
            res.put("message", "请提供要搜索的关键词");
            return res;
        }

        String app = appName != null ? appName.trim() : "";
        String fgPkg = DspBridgeAccessibilityService.getCurrentForegroundPackage();
        String lowApp = app.toLowerCase(Locale.ROOT);

        // Auto-detect app from foreground package if omitted
        String target = "";
        if (lowApp.contains("淘宝") || lowApp.contains("taobao")) target = "taobao";
        else if (lowApp.contains("拼多多") || lowApp.contains("拼多") || lowApp.contains("pdd") || lowApp.contains("pinduoduo")) target = "pdd";
        else if (lowApp.contains("京东") || lowApp.contains("jd")) target = "jd";
        else if (lowApp.contains("抖音") || lowApp.contains("douyin")) target = "douyin";
        else if (lowApp.contains("高德") || lowApp.contains("地图") || lowApp.contains("amap")) target = "amap";
        else if (lowApp.contains("小红书") || lowApp.contains("xhs")) target = "xhs";
        else if (lowApp.contains("b站") || lowApp.contains("哔哩") || lowApp.contains("bilibili")) target = "bili";
        else if (lowApp.contains("美团") || lowApp.contains("meituan")) target = "meituan";
        else if (app.isEmpty() || app.contains("当前") || app.contains("这里")) {
            if ("com.taobao.taobao".equals(fgPkg)) target = "taobao";
            else if ("com.xunmeng.pinduoduo".equals(fgPkg)) target = "pdd";
            else if ("com.jingdong.app.mall".equals(fgPkg)) target = "jd";
            else if ("com.ss.android.ugc.aweme".equals(fgPkg)) target = "douyin";
            else if ("com.autonavi.minimap".equals(fgPkg)) target = "amap";
            else if ("com.xingin.xhs".equals(fgPkg)) target = "xhs";
            else if ("tv.danmaku.bili".equals(fgPkg)) target = "bili";
            else if ("com.sankuai.meituan".equals(fgPkg)) target = "meituan";
        }

        String enc = Uri.encode(kw);
        String deepUri = null;
        String pkg = null;
        String displayApp = app.isEmpty() ? "当前应用" : app;

        switch (target) {
            case "taobao":
                // Taobao's MainSearchResultActivity is unexported on modern builds -> use 4-step macro!
                deepUri = null;
                pkg = "com.taobao.taobao";
                displayApp = "淘宝";
                break;
            case "pdd":
                deepUri = "pinduoduo://com.xunmeng.pinduoduo/search_result.html?search_key=" + enc;
                pkg = "com.xunmeng.pinduoduo";
                displayApp = "拼多多";
                break;
            case "jd":
                String jdJson = "{\"category\":\"jump\",\"des\":\"productList\",\"keyWord\":\""
                        + kw.replace("\"", "") + "\"}";
                deepUri = "openapp.jdmobile://virtual?params=" + Uri.encode(jdJson);
                pkg = "com.jingdong.app.mall";
                displayApp = "京东";
                break;
            case "douyin":
                deepUri = "snssdk1128://search?keyword=" + enc;
                pkg = "com.ss.android.ugc.aweme";
                displayApp = "抖音";
                break;
            case "amap":
                deepUri = "androidamap://poi?sourceApplication=DspWakeBridge&keywords=" + enc + "&dev=0";
                pkg = "com.autonavi.minimap";
                displayApp = "高德地图";
                break;
            case "xhs":
                deepUri = "xhsdiscover://search/result?keyword=" + enc;
                pkg = "com.xingin.xhs";
                displayApp = "小红书";
                break;
            case "bili":
                deepUri = "bilibili://search?keyword=" + enc;
                pkg = "tv.danmaku.bili";
                displayApp = "B站";
                break;
            case "meituan":
                deepUri = "imeituan://www.meituan.com/search?q=" + enc;
                pkg = "com.sankuai.meituan";
                displayApp = "美团";
                break;
            default:
                break;
        }

        host.onToolStatusBadge(displayApp + "搜 · " + kw);
        if (deepUri != null) {
            try {
                Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(deepUri));
                if (pkg != null) view.setPackage(pkg);
                view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (view.resolveActivity(ctx.getPackageManager()) != null) {
                    ctx.startActivity(view);
                    Prefs.appendLog(ctx, "App直达搜索: " + displayApp + " -> " + kw);
                    res.put("status", "ok");
                    res.put("app", displayApp);
                    res.put("keyword", kw);
                    res.put("message", "已直接在" + displayApp + "打开「" + kw + "」搜索结果页");
                    return res;
                }
            } catch (Throwable e) {
                Log.w(TAG, "DeepLink blocked/failed for " + displayApp + ", falling back to 4-step macro: " + e.getMessage());
            }
        }

        // 4-step continuous macro: open app (if not already foreground) -> tap search bar -> fill keyword -> click search!
        if (pkg != null && !pkg.equals(fgPkg)) {
            Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(launch);
            }
        } else if (pkg == null && !app.isEmpty()) {
            execOpenApp(ctx, app, host);
        }

        String macroRes = DspBridgeAccessibilityService.runContinuousInAppSearch(pkg, kw);
        if (macroRes != null && macroRes.startsWith("SEARCHED:")) {
            Prefs.appendLog(ctx, "连贯动作搜索完成: " + displayApp + " -> " + kw);
            res.put("status", "ok");
            res.put("app", displayApp);
            res.put("keyword", kw);
            res.put("message", "已自动在" + displayApp + "搜索「" + kw + "」");
            return res;
        }
        if (macroRes != null && macroRes.startsWith("FILLED:")) {
            res.put("status", "ok");
            res.put("app", displayApp);
            res.put("keyword", kw);
            res.put("message", "已在" + displayApp + "搜索框填入「" + kw + "」，点一下搜索即可");
            return res;
        }

        res.put("status", "error");
        res.put("message", "已打开" + displayApp + "，但未找到搜索框：" + macroRes);
        return res;
    }

    private static JSONObject fn(String name, String desc, JSONObject properties, String[] required) throws Exception {
        JSONObject f = new JSONObject();
        f.put("name", name);
        f.put("description", desc);
        JSONObject params = new JSONObject();
        params.put("type", "OBJECT");
        params.put("properties", properties);
        if (required != null && required.length > 0) {
            JSONArray req = new JSONArray();
            for (String r : required) req.put(r);
            params.put("required", req);
        }
        f.put("parameters", params);
        return f;
    }

    private static Object[] prop(String name, String type, String desc) {
        return new Object[]{name, type, desc};
    }

    private static JSONObject props(Object[]... entries) throws Exception {
        JSONObject p = new JSONObject();
        for (Object[] e : entries) {
            JSONObject schema = new JSONObject();
            schema.put("type", e[1]);
            schema.put("description", e[2]);
            p.put((String) e[0], schema);
        }
        return p;
    }
}
