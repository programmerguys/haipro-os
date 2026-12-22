# LiveFloat 独立悬浮实验

仅供指定的 arm64 Android QA 环境。应用不注册 HOME，不录音、不截屏、不联网。主机只用本应用私有目录投递已审查的 React Native 发布包。摘要检查保证每次激活的完整性，不能代替对来源和代码的审查。

## 离线构建

在本目录运行 `./build.sh`、`./verify-package.sh` 和 `./build.sh lintRelease`。使用 SDK 36、NDK 28、JDK 17、Gradle 9.4.1、RN 0.88.1、Hermes、同级 pixel-host 的 JNI 注册入口和本地 Android 调试签名。所有构建输出在 `~/haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/float-qa/note-fix`。构建、检查均不启动 adb。

## 悬浮工具生成方式

在应用列表打开「悬浮工具」即可切换生成方式。启动设置界面不需要悬浮权限，不会启动语音、请求模型或创建标注。默认 `on_demand`（点开时生成），只有某工具首次打开才开始生成。`parallel`（并行生成全部）在标注时同时启动所有工具的生成，未打开的工具也会消耗额度。每个工具保存自己的交互状态。更改只影响下一次标注。

界面和命令通过同一 ContentProvider 保存和读取配置。用 `query` 读回 `Row: 0 mode=on_demand` 或 `Row: 0 mode=parallel`。可在已打开的设置页从命令切换，单选标记会跟随变化。关闭应用后重开可验证持久化。显式启动 `.MainActivity` 仍只准备会话。

```sh
URI=content://org.haipro.liveos.floatqa.settings/generation
adb -s emulator-5588 shell am start -W -n org.haipro.liveos.floatqa/.SettingsActivity
adb -s emulator-5588 shell content query --uri "$URI"
adb -s emulator-5588 shell content update --uri "$URI" --bind mode:s:parallel
adb -s emulator-5588 shell content update --uri "$URI" --bind mode:s:on_demand
```

权限不足返回 `SecurityException`。允许 root、system、shell、应用自身和平台签名调用。其他应用须经 App Permission Center 的 `taku.control` 授权，查询权限失败时拒绝。URI、字段、类型或枚举值无效时返回 `IllegalArgumentException`。保存失败时保留上次设置并返回 `IllegalStateException`。不支持过滤、排序、插入和删除。

## 独立测试机

仅在明确指定且本包此前未安装的测试机上执行。下文的 SERIAL 和 BUNDLE 由驱动提供。首次开启悬浮显示后，再启动仅负责准备会话的透明 Activity。不要在已有会话期间重复启动。

```sh
P=org.haipro.liveos.floatqa
APK="$HOME/haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/float-qa/note-fix/floatqa.apk"
adb -s "$SERIAL" install "$APK"
adb -s "$SERIAL" shell appops set "$P" SYSTEM_ALERT_WINDOW allow
adb -s "$SERIAL" shell am start -n "$P/.MainActivity"
adb -s "$SERIAL" exec-out run-as "$P" cat files/armed
```

收到 `armed` 后切到独立测试底页。启动时清除上次投递和回执。会话最多 120 秒，热更不延长时限。等待期间没有全屏窗口。可选的 `files/mic` 内容由语音驱动提供，支持 `listening`、`thinking`、`writing`、`loading`。删除文件或写入 `off` 即隐藏。波形只表示阶段，不测量实际音量。顶部提示不接收触摸。

```sh
digest=$(shasum -a 256 "$BUNDLE" | cut -d ' ' -f 1)
adb -s "$SERIAL" exec-in run-as "$P" sh -c "'cat > files/bundle.tmp && mv files/bundle.tmp files/index.android.bundle'" < "$BUNDLE"
printf '%s' "$digest" | adb -s "$SERIAL" exec-in run-as "$P" sh -c "'cat > files/ready.tmp && mv files/ready.tmp files/ready'"
adb -s "$SERIAL" exec-out run-as "$P" cat files/visible
```

`files/ready` 只接受小写 SHA-256，包大小上限 16 MiB。提交后等待 `visible` 匹配摘要再提交下一版。单次载入 15 秒无可见回执则终止会话。若标记或摘要无效，写 `error=REJECTED_BUNDLE`，不会装载错误包。授权未开写 `OVERLAY_PERMISSION`。其余错误查 `files/error` 与 `files/closed`。

## 按钮触发模式

如果没有投递 trigger，首包就绪即挂载。按钮模式请在首包的 ready 前原子写入 `files/trigger`。它接收一个来自外部指令的 JSON 对象，包含 label、x、y、bg、fg、shape。坐标是屏幕中心点归一化值，范围 0 到 1。前景和背景均为六位十六进制颜色，带 #。shape 可为 pill 或 rounded。宿主绘制带叠层标识的黑白胶囊，单入口及当前选中入口反白。触控区高 48 dp。多入口传入含 1 至 4 个对象的 widgets 数组，位置读 files/buttons.json 中每个对象的屏幕像素矩形，模块下标从 0 开始。

顶部的 Skydive 开关只控制展示。它不连接语音服务。展开时底页有一层不接收触摸的浅灰遮罩。Android 写 files/layer.json，expanded 为实际展开状态，x 和 y 是开关的屏幕像素中心，ns 是单调时钟。用以下命令读回状态，替换坐标后点按。等 ns 更新，再检查 expanded。收起会撤下标记命中区并清除位置回执，展开后重新读取矩形。收起、展开及切回已载入工具都不发送生成请求。

    adb -s "$SERIAL" exec-out run-as "$P" cat files/layer.json
    adb -s "$SERIAL" shell input tap "$X" "$Y"
    adb -s "$SERIAL" exec-out run-as "$P" cat files/buttons.json
    adb -s "$SERIAL" exec-out run-as "$P" cat files/selection.json

多入口点某项时，files/selection.json 记下 index 和 ns。收起抽屉写入 index=-1。读回 files/tree.json 的 slot 及各控件，操作坐标为 frame.json 左上角像素加控件在局部坐标中的中心乘 density，点击后核对事件序号、状态及新画面。首包未完成时收起仍接收已请求的增量，保持隐藏。入口超过四个或结构不合法时关闭并记录 REJECTED_TRIGGER。

等待 `files/button.json`，其中 x、y 为左上角坐标，w、h 为实际物理像素宽高。点击后，`files/open.json` 记录屏幕绝对点击位置和时钟。入口保留原位。点击时按屏幕安全区与入口触摸范围，在按钮上方或下方选定面板位置。面板上沿固定，内容增量到达时不移动入口。空间过小且有多个入口时，面板可能暂时遮住其他入口。用户可在生成期间点右上角关闭。未点击时首包留在磁盘上，15 秒加载计时尚未开始。首版载入后，JS 应继续提供关闭入口。会话总时限始终是 120 秒。

## 在已挂载的 RN 内增量更新

初次提交与直接模式一致。首包注册在该运行环境内可接收新组件或数据的全局函数。在 `visible` 匹配初版后，再将经过审查并能直接执行的增量 JS 原子写入 `files/split.js`，将该文件字节的 SHA-256 原子写入 `files/split-ready`。宿主使用固定版本 RN 的本地 split loader 在同一个 Hermes 运行时执行该文件。不要重复注册 AppRegistry，不要投递未编译 JSX。每版都应在组件提交后调用 `StageStore.ready(heightDp)`，高度相同时也需要回执。等 `visible` 匹配本次增量摘要再发送下一版。增量不重载根组件，也不更换 StageStore。仍可使用全包模式重新启动整个运行环境。

## JS 与 Android 回执

注册 `AppRegistry.registerComponent('LiveFloat', ...)`。窗口左右各 16 dp，底部留 52 dp，圆角 28 dp。渲染根节点用自然高度。三个同步方法均返回布尔值。

- 在根组件 onLayout 后调用 `NativeModules.StageStore.ready(heightDp)`。原生根据内容调整窗口高度，窗口外的触摸交给底页。首次请求写 `ready-frame.json`。布局后写 `frame.json` 和 `visible`，收起阶段条。重复调用可调整高度。frame 的 x、y、w、h 是屏幕绝对物理像素，另含 density 和 sha256。有标注入口时，frame.json 的 viewportDp 和 StageStore.viewport() 给出可用面板高度，上限为 440dp。RN 固定标题，内容超出可用高度时在面板内滚动。
- `report(jsonString)` 接受 JSON 对象，原文写入 `tree.json`，其时间和包摘要写入 `tree-time.json`。窗口根的最新触摸写入 `touch.json`，down、up 或 cancel 的 x、y 均为屏幕绝对物理像素。所有时间 ms 为 System.currentTimeMillis，ns 为 SystemClock.elapsedRealtimeNanos。
- `close()` 在单入口时结束会话，多入口时收起当前抽屉。主机可用 `adb -s "$SERIAL" shell run-as "$P" touch files/stop` 请求退出。熄屏、锁屏、撤权、超时也会撤窗。正常退出删除 JS 包、armed 与 visible，保留最后一组交互回执并写 closed。核对后只清理本次安装的 QA 包。

visible 说明布局回执已到达。最终视觉、跨应用点击与页面状态仍需分别检查实际截图、触摸坐标和状态变化。
