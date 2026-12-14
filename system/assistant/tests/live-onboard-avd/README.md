# LiveOS 首次开机实验

只针对已准备好的 `emulator-5576` / `LiveOS_Onboard_Agy`。这是 Android 的真实 Home 与 React Native 引导界面。生成端是同一 AVD 里已有的 agy。开发机自动检查 RN 源码、签名、热更新。没有真机和其他模拟器依赖。确认过答案后，用户点击生成桌面，agy 另写一个完整的 RN 桌面程序，经过检查与签名后在真正的 Android Home 上运行。

## 体验

- 运行本目录的 `open.command`，会打开专属模拟器并继续当前进度。关闭显示窗口不会清除回答。
- 明确需要放弃当前体验时，运行 `open.command --new`。只重置本模拟器的测试引导，已登录的 agy 包保留。重置后版本递增，旧屏不再显示。
- 页面上的试用不触发生成。用户确认一次，系统只接收本次问题与答案，等待期间可先进入桌面。生成未通过时会自动重试一次，仍失败可手动重试。完成或跳过后不会主动重新提问。
- 当前脚本使用同一开发机上的 RN 构建工具。保持 Mac 开机联网。关闭开发机、退出工作进程或离开引导时，不会在后台独立发布下一屏。重新运行入口可恢复。不会安装 macOS 登录项。

## 最后一屏与个人桌面

- 没有回答时直接跳过，继续使用系统桌面。有确认过的回答时，选择「生成我的桌面」，保存本轮请求并显示等待页。普通题目的提交仍只触发下一屏。等待时可放弃并进入基础桌面。
- `desktopRequested: true` 和非空 `answers` 共同触发 `event=desktop`。指令来自 `docs/live-os/onboard/desktop.md`，模型接收有序问答，独立编写 `src/livehome/GeneratedDesktop.tsx`。不传原始应用目录或工具数据。宿主给出原生边距、已安装应用的运行时列表、应用启动、全部应用和按本次设置隔离的本地数据接口。程序自行决定是否存储、存什么，以及功能与布局。没有人群表或预制页面。
- 真实的生成源码通过 `node system/agent-app/scripts/onboard-check.mjs --desktop <file>` 检查。签名包先在引导页完成热更新。确认提交、进程与版本无误后，才打开这一模拟器的 RN Home 开关、以版本校验切换到承载 RN 的 classic 模式并执行原生 `onboarding/live-enter`。不改变预置系统镜像。默认关闭其余实时界面槽位，不覆盖原有设置。承载模式保留系统下边栏。点击「全部应用」可找到常规应用以及「切回系统桌面」。
- 模型或检查失败可以重试，生成期间发生改选、重开、退出时丢弃过期请求。Home 冷启动校验引导 revision 和请求标记，失效时不加载上轮个人桌面。桌面程序自己的内容由 AsyncStorage 按设置版本隔离；重新设置不读取上次工具数据，也不会删除旧数据。已有桌面不需要在线生成即可运行。
- 在已核验专属 AVD 中，用 `adb -s emulator-5576 shell content call --uri content://org.agentos.agent.home --method status --arg '{}'` 查看 Home 模式。按需在测试版引导上用 `onboarding/live-save` 提交版本一致的 `{expectedRevision,state}`（state 必须保留已确认 answers 并明确 desktopRequested）。设备侧 `TakuLiveHome` 日志、首帧和实际操作共同验证桌面。单独的构建成功不能代表功能验收。当前无通用外部工具接口读取不同桌面内部的任意自定义数据。

## 生成与观测

开机时 Android 选择 `org.agentos.agent/.home.HomeActivity`。测试进程只在这个 Home 可见、引导 active 且 Android 已开机时发起本轮请求。第一轮只给出语言、交互能力、允许公共图库搜索的标记和空答案，无预设人群。每轮指令来自 `docs/live-os/onboard/agy.md`、本目录的 `interview.md` 和真实答案。模型可自行决定结束。改选使依赖旧回答的后续信息失效。只有明确点击进入才会执行原生的 live-enter。

Android 端使用本项目同签名的测试 runner 执行 agy，保证 Android 启动并管理应用进程。请求和输出只暂存在目标应用的私有缓存，返回后清理。运行日志只记录状态、轮次、耗时与错误类别。开发机可以接触已确认的答案和源码，本地测试快照及已签名的包可能含有生成内容，不应当作公开素材分发。不要在实验中输入密码、验证码等敏感资料。

以下命令限已经核验的测试实例。读取当前状态会显示已确认的答案，避免保存或向外发送输出。

```sh
adb -s emulator-5576 emu avd name
adb -s emulator-5576 shell content call --uri content://org.agentos.agent.home-onboarding --method onboarding/live-read
tail -n 8 out/live-onboard-qa/first-boot/flow.log
```

应用与命令行均使用同一个 native revision。已有 `onboarding/live-save` 接受 `expectedRevision` 和 `state`，版本冲突会拒绝。测试驱动检测到状态变化后生成对应的 RN 源码，检查当前 revision 后再交给既有 hotpush。每屏有运行时版本校验，防止热更新期间的迟到结果覆盖新进度。回执必须是 COMMITTED 且 cut、进程不变，并有首帧时间。静态检查能阻止常见的生成错误，不能证明任意 JavaScript 安全，因此只在隔离测试环境运行。

## 本机重建

已有测试 AVD、调试签名、标准 RN QA 快照和 APK 是本机前置条件。默认 Home 原为 `lab.liveos.device/.MainActivity`，原测试设置为空。安装 QA Home 后设置 `taku_onboarding_test_mode=1`、将 Home 切换到 RN。运行 `stage.sh` 同步驱动与源码并构建、安装测试 runner。首次需在引导打开时从 `out/live-onboard-qa/first-boot` 执行 `./push.sh` 下发无预设的等待页，再运行入口。不要同时运行多个发布进程。使用 `python3 -B -m unittest test_flow test_desktop` 与 agent-app 中的 `node --test src/liveonboard/*.test.mjs scripts/onboard-check.test.mjs` 回归。

可通过 `onboarding/reset` 重开仅测试实例的引导。结束实验并需要恢复旧启动器时，在该 AVD 上把默认 HOME 设回 `lab.liveos.device/.MainActivity`，删除本轮设置的 `secure taku_onboarding_test_mode`。无需清除 app 数据。
