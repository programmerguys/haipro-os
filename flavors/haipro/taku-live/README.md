# Taku Live

系统内置的实时语音与屏幕操作：看得见主屏，听得到用户说话，也能替用户操作手机。它和系统助手里较早的「Live Talk」（Gemini、Grok 的实时通话）是两个功能。代码里的 `Skydive` 只指它所用的 OpenAI 协议及其客户端，其余一律叫 Taku Live。

入口在系统助手的快捷浮层。长按电源键，在文字输入框旁选「Taku Live」。打开面板不会开始会话。原有 Live Talk、听写和普通对话继续使用原来的入口和供应商。

也可以让长按电源键直接开始，见[长按电源键直接开始](#长按电源键直接开始)。此项默认关闭。

普通操作面板可在投屏中查看。显示设备码和登录错误的独立窗口始终禁止捕获，出现这类提示时请在手机上完成或取消登录。屏幕共享期间返回面板会暂停采集，投屏和服务端的画面共享是两条独立路径。

## 实时摄影棚

在已配对的 Mac 上打开 Taku Connect Mesh，点击手机旁的 Taku Live。手机从 Taku Connect 的添加设备页进入 Taku Live Studio，点选对应 Mac。手机默认使用双手触控，左手运镜、右手调光。相机是独立的可选模式。只有用户主动开始 Taku Live 语音并共享画面后，系统助手才会接受针对当前摄影棚的明确语音请求。

当前源树的本机指令为 `@ff scene TEXT`。Pixel 上沿用 widget24 的系统版本使用 `@taku scene TEXT`，也兼容该指令。示例为「锁住镜头，左手改成调光」。系统只向已连接且位于前台的 `content://ai.taku.connect.live` 提交一次 instruction，先读 status 取得 sessionId，再按同一会话、同一 lastId 等待 rendered。失去前台、权限或超时未确认时，不能自动重复写入或改用普通任务执行。这个入口不允许开启摄像头、创建新连接、批准建议或授予权限。

## 组成与来源

- [Freefall 0.4.2](https://github.com/colonelpanic8/freefall/tree/v0.4.2/android) 的 Android 源码来自提交 `24083cf351b5c012816385c0f5b19f597507ca50`，Copyright (c) 2026 Ivan Malison。[MIT 许可](src/main/assets/FREEFALL-LICENSE.txt)随系统组件分发。保留上游 Kotlin 命名空间以便比较升级。仅编译库源码、资源及测试，没有上游的 Application、桌面图标、独立安装包、Shizuku 进程、Portal 服务或独立的应用悬浮窗权限。原版画笔、文字标注和手势反馈接入本机已授权的屏幕服务。通过系统助手的 WorkingGlowOverlay 显示边缘光环。
- [taku-home](../../../system/agent-app/modules/taku-home/android/build.gradle) 将本目录源码编入 `org.agentos.agent`。入口、锁屏、会话仲裁、屏幕授权和执行由系统助手模块管理。WebRTC SDK Android 150.7871.10 与声明见 [SDK 许可](src/main/assets/webrtc-sdk-LICENSE.txt)和 [WebRTC 声明](src/main/assets/webrtc-NOTICES.md)。保留 R8 所需 JNI 名称。
- 此模式使用第三方开源客户端实现，未获得 OpenAI 官方 Android Skydive SDK 支持。没有将 Mac 或其他客户端上的身份迁入系统组件。原版应用是否已登录、是否授予 Shizuku 均不影响本组件的权限判断。自有系统面板需单独登录。实时服务可用性及额度取决于账户和服务端，不能从构建成功推断。
- UI 和 Agent 共用 [SystemTakuLive](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/SystemTakuLive.kt)。[系统接口](../../../system/assistant/assets/skills/taku-open-access/SKILL.md#taku-live-real-time-screen-and-voice-control)仅在权限中心允许后开放。入口只带出用户面板，不代替用户确认，不提供原始屏幕、文本、远程指令或登录数据。

## 长按电源键直接开始

在确认框勾选「以后长按电源键直接开始」，或在面板的设置里打开「长按电源键直接开始」。两处都会先说明：长按后立即共享屏幕和麦克风，消耗账号额度，不再逐次确认，也不再打开助手浮层。打开后：

- 已解锁且没有会话时，长按电源键立即开始，当前应用留在最前面。手机先提示「正在启动 Taku Live」。连接需要几秒，这期间说的话服务端听不到。手机双震并显示「正在听」后再开口。没有双震而提示麦克风没有声音时，请检查系统的麦克风开关。
- 会话中再长按一次就结束，连接途中也可以。
- 缺少登录、屏幕辅助、麦克风或通知权限，或者在设置里关闭了麦克风时，不会开始，改为打开面板并说明原因。其他语音会话占用时只提示。通知栏、权限弹窗等受保护界面不能共享，会提示换到其他应用。锁屏时不会开始。
- 使用手势导航和 HaiPro 桌面时，双击底部导航条仍可打开文字助手。要关闭此项，到 Android 无障碍设置的「Taku Live」里打开设置，或在会话中点通知里的「返回面板」，也可以让 Agent 关闭。
- 只认系统报告的电源键长按。旧版本没有报告来源时，要求侧键刚被按住。Agent、接口调用和 `cmd voiceinteraction show` 都不能开始会话，照常打开助手。
- 退出登录，或在手机上关掉此项，会同时撤回授权。Agent 可以随时关掉它，只有授权仍在时才能重新打开。

「让助手开口」在同一处设置，默认打开。

## 启动速度

一次启动要等三件事：本机准备、与服务端握手、媒体连接。能提前做的都提前做，代价是内存：

- 打开面板或长按电源键的瞬间，[EarlyConnection](src/main/java/io/github/colonelpanic8/freefall/skydive/EarlyConnection.kt) 先建好到 `chatgpt.com` 的 HTTPS 连接，会话请求直接复用。经 VPN 时单是 TLS 握手就要 1～3 秒。这个请求不带账号和内容。平时解锁手机不会联网。
- 首帧截图和媒体连接同时进行。服务端只需要画面尺寸，由屏幕尺寸直接算出；如果前台应用转了屏，按实际尺寸重连一次。画面和声音仍然要等两者都完成才发送。
- 打开了「长按电源键直接开始」时，屏幕服务启用 5 秒后就载入 WebRTC 和应用名称。
- 会话一开始就让音频引擎载入本机声音，并保留到会话结束，第一句话不用等模型。

`adb logcat -s TakuLive TakuAudio` 给出每次启动的耗时：`ready … ms after the start` 是总时间，`connected in …` 分为本机准备、服务端应答、媒体连接和服务端问候。

## 授权、操作和限制

仅用户手动开启 Android 设置 → 无障碍 → Taku Live。Android 框架以 BIND_ACCESSIBILITY_SERVICE 绑定内置服务。为判断哪个窗口在最前面，它声明了系统的窗口读取能力，只使用窗口编号、焦点和事件所属包名，不读取控件树、窗口标题、文字或按键。用户确认本次会话，或打开过「长按电源键直接开始」并亲自长按电源键后，才能共享主屏。在会话中可将屏幕画面及已启用的麦克风声音发给 OpenAI，使用账号额度。服务端收到的画面可能包括屏幕上显示的私人数据。请先关闭敏感内容。建议优先在无私人账号的隔离设备上验证。

- 自有执行器接受点按（含双击、三击）、长按、滑动、拖动、双指缩放、返回和主页，以及下一节的键盘操作。任意命令和白名单以外的键码不开放。主屏画面与手势使用同一显示器，不能跨用后台工作区坐标。
- 用户已放开 Android 系统设置和密码框。权限弹窗和安装弹窗由用户自己点。Android 14 起权限弹窗不透露所属应用，所以归属不明的窗口超过 350 ms 就暂停会话，回到普通应用后自动继续。安装弹窗会结束会话。
- 仅主屏、已解锁、当前会话和有效窗口才可操作。以持有输入焦点的窗口为准，未知窗口和已列入保护的系统界面阻断。麦克风绿点、音量条和横幅通知不取得焦点，不会暂停会话，横幅内容会随主屏画面一起共享。系统的安全图层可能在整屏截图里被遮黑，不能保证识别每个应用的敏感页面。相同窗口内的内容更替仍需真机验证。
- 正常条件下屏幕请求最小间隔 425 ms，约每秒 2.35 帧上限，不等于视频编码的帧率保证。没有时间戳、过期、未来时间或跨窗口的手势会被拒绝。可以对手机说话，回复通过屏幕标注、面板或通知显示。「让助手开口」打开时，助手可以用 `@ff say` 开口；标注和文字始终不出声。
- 屏幕画笔和标签通过不接收触摸的无障碍浮层绘制。Android 13 及以上在共享首帧后点亮边缘光环，暂停或结束会释放。光环表示屏幕共享状态，麦克风状态另看系统通知。共享屏幕可能包含标注。
- 返回面板或展开通知栏时暂停画面和音频发送。主动继续才恢复。权限弹窗是例外，处理完会自动继续。会话中再次长按电源键会直接结束会话，不打开快捷浮层，也不截屏，要回到面板请点会话通知。长按电源键、离开暂停面板、锁屏、服务断开或点击通知结束会话时，停止后续派发，已交给系统的手势可能仍然完成。通知与录音权限须由用户按需许可。打开浮层或面板本身不会开始计费会话。

## 打字、朗读和本机指令

- **打字**：Android 13 及以上。[ScreenKeyboard](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/ScreenKeyboard.kt) 通过无障碍输入连接写入当前焦点输入框，与用户的键盘并存，不读取输入框内容。支持任意语言、Enter、退格、Tab、方向键、Cmd+A/C/X/V/Z，Ctrl 组合按原键发送，终端里 Ctrl+C 是中断。终端这类没有文本类型的输入框逐字发送，因为系统一次只把一个字符转成按键。
- **`@ff` 指令**：Skydive 协议没有自定义命令，本机扩展借用 `computer.text` 里以 `@ff` 开头的短语：`open` 按名称打开应用，`look` 放大局部画面，`say` 朗读，`task` 派给后台 Agent，`zoom` 双指缩放。模型只会得知本机实际可用的指令。
- **反馈**：协议不接受失败原因，所以原因和放大画面都画进发出的视频，用户屏幕上看不到。
- **朗读**：[TakuLiveVoice](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/TakuLiveVoice.kt) 使用本机音频引擎的中英双语女声（Matcha，`zh-CN-local-200`，引擎版本 3 起自带）；旧引擎上改用 Taku Audio 里选好的朗读声音。这是默认声音，语速默认 1.2 倍，可在「设置 → 语速」里改。朗读期间上传的是静音，否则模型会把手机的声音当成用户。
- **联网朗读**：默认不用。用户在「设置 → 声音」里选了 Fish Audio 的声音、存了 API Key 且手机联网时，回复先由 [FishSpeech](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/FishSpeech.kt) 朗读：`POST https://api.fish.audio/v1/tts`，模型 `s2-pro`，24 kHz 单声道 PCM，边收边播。没有 Key、没有网络、3 秒内没有首段声音、HTTP 4xx/5xx 或中途断流时，剩下的内容从被切断的分句起交给本机 Matcha，Matcha 读不了再交给 Kokoro。出错后 30 秒内只用本机声音；401、402、403 之后不再使用这个 Key，直到换一个。
- **Fish Audio API Key**：只能在面板的「设置 → 声音」里选了 Fish Audio 的声音后填写，由 Android Keystore 中的密钥加密保存，不进备份，不再显示。Agent 和 `assistant/taku-live-*` 接口只能看到有没有 Key，不能读取或写入。回复的文字会发送给 Fish Audio。
- **什么时候开口**：提示词要求以屏幕标注为主，只在需要用户回答、标注说不清楚、或耗时任务结束时说一句短话。一句念完才念下一句。
- **开口打断**：只用于 Fish Audio 的声音。本机 Matcha 的回声在 Pixel 9 上和真人一样响（8 次播放 8 次误触发），所以本机朗读一定会念完，期间听不到用户。Fish Audio 朗读时 [SpeechGate](src/main/java/io/github/colonelpanic8/freefall/skydive/SpeechGate.kt) 在本机比较麦克风音量和扬声器回声，开播一秒后，持续约 0.4 秒的人声会立刻停止朗读并恢复上传。这 0.4 秒本身不会上传。门槛来自 Pixel 9 在三档音量下的回声实测。
- **后台任务**：[TakuLiveTasks](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/TakuLiveTasks.kt) 把语音请求送进同一个 agy 会话。空闲时开始一轮，运行中以 steer 送入。结果以文本回到 Taku Live 会话。关闭语音不会取消任务，答案留在聊天里。

## Pixel 9 语音验收

1. 系统助手的「Taku Live」面板中，用户打开无障碍设置，开启「Taku Live」。返回面板点「登录」，在浏览器中亲自完成账号授权。不要分享设备码或登录界面。
2. 确保当前桌面没有敏感内容，点面板中央的圆形按钮并确认本次共享。看到边缘光环并确认麦克风已启用后，先说「只圈出计算器图标，先不要打开」，确认落点。然后说「打开计算器，按 7 加 8 等于，停在结果页」。
3. 验收时分别核对麦克风信号、标注、动作数、目标应用以及结果 15。没有屏幕证据时，动作完成数不能单独作为任务完成的依据。日常使用无需 ADB。测试完成后立即再次长按电源键，或在面板、通知中结束，确认停止采集和录音。
4. 打开「长按电源键直接开始」，在普通应用里长按电源键。确认应用留在最前面，双震后说的话有反应，再长按一次后光环和麦克风指示都消失。记录从长按到双震的时间。然后双击导航条，确认文字助手仍能打开。
5. 测试拒绝、撤回和权限变化。用系统界面确认正常返回无共享状态。不要把账号、画面或录音保存到调试日志。

## 源码验证

在已有 Expo 预构建环境的 system/agent-app/android 执行以下检查，不安装软件或开始会话。

```sh
./gradlew :taku-home:testDebugUnitTest :taku-home:compileReleaseKotlin :taku-home:mergeReleaseAssets :app:processReleaseMainManifest
./gradlew :app:processReleaseResources :app:checkReleaseDuplicateClasses :app:mergeReleaseNativeLibs :taku-home:lintRelease -PreactNativeArchitectures=arm64-v8a
```

发布构建在签名前调用 `verify-webrtc.sh`，检查最终 DEX 中的 `org.jni_zero.JniZero.init()`。WebRTC 150 在 JNI_OnLoad 里按名字查找该入口。只保留 org.webrtc 会在 R8 裁剪后触发原生进程崩溃。升级 SDK 时应在独立 ARM64 模拟器上用 release 产物实际加载音视频库，再做连接测试。静态方法检查不代表加载、媒体连接或语音识别成功。

发布前仍需系统签名构建及隔离 ARM64 模拟器验收。依次检查以下场景。

1. 未打开「长按电源键直接开始」时，长按电源不触发共享，面板可关闭，原来的语音和文字功能可用。验证投屏时能看见普通按钮，授权窗口的内容只在手机上显示。授权窗口不可截图或录屏存档。
2. 未登录、拒绝通知或取消会话时，无登录迁移、无远程屏幕和手势。
3. 经用户授权后，用无敏感内容的主屏验证读取、会话启动、点按、回执、返回面板暂停和恢复。比对 GUI 与受控接口的状态，另测用户切换窗口、旋转、熄屏、授权撤销和过期操作。
4. 对照无障碍服务开关、屏幕共享指示、麦克风指示和停止后资源释放，最后再用 Pixel 9 独立验证。不得从上游应用的运行结果推断本系统集成已在设备上通过。
