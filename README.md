# HyperOS-DSP-VoiceBridge（DSP 语音唤醒桥 v2.6.0）

> 免 Root、免解锁 BL、零第三方依赖，复用小米/红米手机原生 **高通 DSP 硬件低功耗语音唤醒（`com.miui.voicetrigger`）**，实现 **0 待机耗电** 的 **Gemini Live 全穿透置顶实时语音助手** + **侧边电源键 ChatGPT / Gemini 双助手自由切换**。
>
> 已在 **REDMI K90 Ultra（国行 HyperOS 4.0.11.0 / Android 17）** 实机验证。

---

## 一、核心架构（双通道互不冲突）

```text
┌─────────────────────────────┐      ┌────────────────────────────────┐
│   自定义唤醒词（高通 DSP）    │      │        长按侧边电源键           │
│   com.miui.voicetrigger     │      │   launch_google_search (0)     │
└──────────────┬──────────────┘      └───────────────┬────────────────┘
               │ 零功耗硬件中断                       │ 系统默认数字助理
               ▼                                      ▼
   DspBridgeAccessibilityService         ChatGPT 语音助手 / Google Gemini 悬浮窗
   (静音小爱通道 11 + 90ms 并行退场)       (内置重启自动守护防 HyperOS 重置)
               │
               ▼
   LiveVoiceOverlayService (v2.6.0)
   ├── 底部全穿透视觉层 (FLAG_NOT_TOUCHABLE，不挡微信输入框/系统弹窗)
   ├── 右下极简纯白单色静音/关闭图标 (支持上下拖动)
   ├── Gemini Live v1beta 双向流式语音 (5 级模型逐级顺延兜底)
   └── 本地 Function Calling 工具箱 (Home Assistant 米家白名单 / 淘宝4步搜索 / 微信剪贴板 / 看屏等)
```

---

## 二、核心特性（v2.6.0）

1. **真正免 Root · 待机 0% 耗电**
   - 不开后台持续软件录音，不轮询麦克风，不依赖电脑持续连接。
   - 仅在原生高通 DSP 唤醒词触发瞬间启动悬浮窗服务；静默 **15 秒** 或语音说 **「退出 / 拜拜 / 下线」** 后彻底销毁所有窗口与音频资源。

2. **极简全穿透视觉浮窗**
   - 底部无边界渐变光雾 + 液态玻璃球 + 彩色 Google Gemini 四角星。
   - `FLAG_NOT_TOUCHABLE` 100% 触摸穿透，完全不遮挡微信输入框、导航按钮或系统弹窗。
   - 右下角仅保留两个极简纯白单色图标（静音 / 关闭），支持上下拖动微调位置。

3. **远场高清收音 + 外放回音尾屏蔽 + 「原声我在」秒回**
   - 采用与豆包输入法同级的 **`VOICE_RECOGNITION`** 远场麦源（避免 `VOICE_COMMUNICATION` 过度压音）。
   - **扬声器回音尾屏蔽**：外放时在 AI 说话期间及播完后 **650ms** 自动暂停麦上行，彻底消除自言自语回音循环；戴蓝牙/有线耳机自动恢复全双工打断。
   - **真实原声缓存秒回**：首次唤醒自动缓存 Gemini 当前音色的一句「我在」（本地约 24 KB），后续唤醒 `<15ms` 零等待响应，同时后台并行完成 WebSocket 建连。

4. **5 级模型严格顺延兜底（冷却到期自动恢复首选）**
   - 顺位：`gemini-live-1` → `gemini-4-live` → `gemini-3.8-live` → `gemini-3.1-flash-live-preview` → `gemini-2.5-flash-native-audio-preview-12-2025`。
   - 额度耗尽 / `429` / `1008`：仅冷却当前单个模型 **30 分钟**，顺延下一位；
   - 临时过载（`1011`/`1013`）：仅冷却 **5 分钟**；
   - 网络闪断（`1006`）：**0 分钟不冷却**，原地重连当前模型。
   - 冷却到期后自动重新从首选 **`gemini-live-1`** 启动，首页实时显示当前模型与剩余冷却时间。

5. **本地 Function Calling 工具箱**
   - **米家智能家居（Home Assistant REST API）**：支持 Tailscale 私网 + 局域网双地址快速回退，严格执行 `entity_id` 与 `allowed_services` 双白名单校验（默认拦截炉具、阀门、摄像头、门锁、冰箱等高危设备）。
   - **App 内搜索与淘宝 4 步连贯搜索宏**：支持拼多多/京东/抖音/高德等 DeepLink 直达搜索；对淘宝等未导出搜索页的 App 自动执行「打开 App → 点顶部搜索栏 → 填关键词 → 点搜索」连贯动作。
   - **语音输入框填字**：在淘宝、拼多多、Gemini 等开放页面直接填入焦点输入框（默认不自动发送）；在微信等反无障碍屏蔽页面自动写入剪贴板并提示点输入法粘贴。
   - **更多常用工具**：静默按需看屏（`AccessibilityService.takeScreenshot()`）、手电筒/切歌/音量、本地个人记忆备忘、支付宝付款码/微信扫一扫、拨打电话、高德导航、闹钟/倒计时、Google 实时搜索。
   - **0.28 秒本地秒退拦截**：兼容简繁体，识别「退出 / 你退出吧 / 退下 / 下线 / 再见 / 拜拜 / 不用了」立即彻底退出（自动避开「退出导航」等针对其他 App 的指令）。

6. **极度轻量 · 零第三方依赖**
   - 纯 Java 编写（自研极简 RFC 6455 TLS WebSocket 客户端 + 原生 AudioRecord/AudioTrack），无需 Gradle / OkHttp，编译签名后 APK 仅 **~93 KB**。

---

## 三、项目目录结构

| 文件 | 职责说明 |
| :--- | :--- |
| `src/com/mwl/dspwake/DspBridgeAccessibilityService.java` | 监听 DSP 唤醒状态切换、静音小爱通道、重启守护电源键默认助理、按需读屏/填字/4步搜索宏 |
| `src/com/mwl/dspwake/LiveVoiceOverlayService.java` | 系统级全穿透置顶浮窗管理、15 秒静默退出、本地秒退拦截、原声「我在」缓存 |
| `src/com/mwl/dspwake/GeminiLiveClient.java` | `v1beta` `BidiGenerateContent` 会话管理、5 级模型顺延兜底、VAD 与 `MINIMAL` 低延迟配置 |
| `src/com/mwl/dspwake/AudioEngine.java` | 16kHz `VOICE_RECOGNITION` 录音 + 24kHz `USAGE_MEDIA` 高清播放 + 扬声器回音尾屏蔽 |
| `src/com/mwl/dspwake/SimpleWebSocket.java` | 零依赖异步 RFC 6455 TLS WebSocket 客户端（独立发送线程防阻塞录音） |
| `src/com/mwl/dspwake/AssistantTools.java` | 15 项本地 Function Calling 工具声明与执行（含 `search_in_app`、`close_assistant` 等） |
| `src/com/mwl/dspwake/HomeAssistantClient.java` | Home Assistant REST API 客户端与严格设备白名单示例（**请替换为自己的实体 ID**） |
| `src/com/mwl/dspwake/A3MinimalOverlayView.java` | 零分配复用 Shader 的 30fps 底部光雾 + 液态玻璃球 + 彩色 Gemini 四角星动画 |
| `src/com/mwl/dspwake/TinyOverlayIconView.java` | 右侧极简纯白单色静音/关闭悬浮小图标 |
| `src/com/mwl/dspwake/Prefs.java` | Device Protected Storage 持久化配置与本地密钥存储 |
| `src/com/mwl/dspwake/MainActivity.java` | 设置界面（模式切换、Key/HA 配置、音色、模型冷却查看与重置、日志与联调测试） |
| `src/com/mwl/dspwake/BootReceiver.java` | 开机后自动守护电源键默认助理设置 |
| `src/com/mwl/dspwake/LiveVoiceOverlayActivity.java` | 权限申请与快速预览入口 |
| `src/com/mwl/dspwake/WakeTrampolineActivity.java` | 锁屏唤醒跳板 |
| `build.ps1` | Windows 一键编译与 APK v3 签名脚本 |

---

## 四、使用与编译说明

1. **生成自己的签名密钥**（请勿使用或提交他人 keystore）：
   ```powershell
   keytool -genkeypair -v -keystore dspwake.keystore -alias dspwake -keyalg RSA -keysize 2048 -validity 10000
   ```
2. **替换你的 Home Assistant 地址与设备白名单**：
   - 在 `HomeAssistantClient.java` 中将 `example_*` 示例实体替换为你自己 Home Assistant 中的安全设备实体 ID。
   - API Key 与 HA 长期令牌**不要写进代码**，安装后直接在 App 设置页填写（仅加密保存在手机本地）。
3. **编译与签名**：
   ```powershell
   powershell -ExecutionPolicy Bypass -File .\build.ps1
   ```
4. **手机端必开权限（HyperOS 4）**：
   - 安装后在 App 内开启 **无障碍服务**（`DSP语音唤醒转发桥`）；
   - 在系统 `应用设置 → 其他权限` 中允许：**显示悬浮窗**、**后台弹出界面**、**锁屏显示**、**自启动**；
   - 省电策略设为 **无限制**；
   - 可选：通过 ADB 授予重启守护电源键默认助理所需权限：
     ```bash
     adb shell pm grant com.mwl.dspwake android.permission.WRITE_SECURE_SETTINGS
     ```
5. **电源键跟随默认数字助理配置（保留原功能）**：
   ```bash
   adb shell settings put system long_press_power_key launch_google_search
   adb shell settings put global power_button_long_press 0
   ```

---

## 五、已知限制与安全提示

- **微信 / WorkBuddy 输入框屏蔽**：腾讯系 App 在 HyperOS 4 上对第三方无障碍服务屏蔽了界面节点树（返回 `[0,0][0,0]`），本工具遵循合规原则不做任何伪装绕过，自动退回 **剪贴板复制**（配合输入法剪贴板条一键粘贴）。
- **隐私与安全**：请勿将个人签名密钥（`.keystore`）、Gemini API Key 或 Home Assistant 长期访问令牌提交到公开仓库；智能家居白名单切勿纳入炉具、阀门、摄像头或门锁等高危设备。
- **HyperOS 4 系统限制**：国行 HyperOS 4 已在免 Root 环境下禁止 `pm uninstall --user 0` 与 `pm disable-user` 卸载/停用系统包，本方案全程免 Root 合规运行，不修改系统分区。

---

## 六、许可证

本项目仅作学习与个人设备自动化研究交流使用（MIT License）。
