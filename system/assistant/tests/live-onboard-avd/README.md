# LiveOS 首次开机实验

只针对已准备好的 `emulator-5576` / `LiveOS_Onboard_Agy`。这是 Android 的真实 Home 与 React Native 引导界面。默认生成端是同一 AVD 里已有的 agy。开发机也可显式选择 [GPT-OSS 单文件编辑循环](../live-voice-edit/README.md)。开发机自动检查 RN 源码、签名、热更新。没有真机和其他模拟器依赖。确认过答案后，用户点击生成桌面，当前生成器另写一个完整的 RN 桌面程序，经过检查与签名后在真正的 Android Home 上运行。

## 体验

- 运行本目录的 `open.command`，会打开专属模拟器并继续当前进度。关闭显示窗口不会清除回答。
- 明确需要放弃当前体验时，运行 `open.command --new`。只重置本模拟器的测试引导，已登录的 agy 包保留。重置后版本递增，旧屏不再显示。
- 页面上的试用不触发生成。用户确认一次，系统只接收本次问题与答案，等待期间可先进入桌面。首次提交后先预检。使用 agy 开机测试服务时，若源码不合格且问题仍有效，最多请模型纠正一次。网络错误、重复投递和过期回答不触发这次纠正。完成或跳过后不会主动重新提问。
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


## 生成式设计基础库

生成的 Onboard 和 Desktop 都能从 `../livekit` 按名称导入排版、控件、图形、交互与计时工具。接口见 [设计指导](../../assets/skills/haipro-live-os/references/livekit.md)。[模块入口](../../../agent-app/src/livekit/index.ts) 与页面一起由 Metro 打包。模型决定布局、数据、选择和业务规则，新增功能不需登记页面类型。agy 继续直接输出 TSX。

## GPT OSS 的首启和桌面生成

给已配置个人凭据管道的工作进程指定 `LIVEOS_UI_MODEL=gpt-oss-120b` 时，新屏默认使用 [MDX](../../assets/skills/haipro-live-os/references/mdx.md)。初始提问、回答后追问、改选和确认进入后的 Home 都使用同一生成循环。首启和桌面分别传入目标能力说明，不会预填身份、布局或下一题。已有 TSX 的局部编辑继续操作原文件。如需在测试时单独对照 TSX 输出，可设置 `LIVEOS_UI_FORMAT=tsx`。解析失败不会静默换模型或改走其他格式。

本地首次运行前，在仓库根目录执行 `npm ci --prefix system/agent-app/scripts/mdx` 安装锁定的编译依赖。开发机把 MDX 作为标准输入传给 `node system/agent-app/scripts/live-mdx.mjs onboarding` 或 `node system/agent-app/scripts/live-mdx.mjs home`。仅编译，不在开发机执行模型代码。检查失败时在原 MDX 上做局部修正。每屏生成与修正合计最多三次请求。只有通过原生接口、类型和视觉预检的 TSX 才进入已有签名、版本核对与热更新流程。发布重试沿用同一产物。运行 `python3 -B -m unittest test_mdx_screen test_flow test_desktop` 可离线核对生成入口和编译协议。

## 整屏设计与实现

设置 LIVEOS_UI_MODEL=gpt-oss-120b 和 LIVEOS_UI_FORMAT=mdx 后，新建整屏桌面可显式选择 LIVEOS_UI_QUALITY=loop。三步分别按需读取 haipro-live-os/references 下的资料。

1. GPT OSS 按 home-art.md 生成这一次专属的 Artwork 原生组件。独立画法参考 home-etching.mdx 仅在这一轮出现，不会被运行时追加到文件。
2. GPT OSS 读取本次原始需求、刚生成的组件、home-compose.md 和 home-bindings.md，续写交互式桌面。视觉组件只显示数据，交互状态由页面持有。独立的 home-composition-study.mdx 演示文字、图形、按钮和系统入口的配合，不用作待填充的页面。两段 MDX 一起编译。编译器、宿主类型检查和布局检查均通过后才有可用页面。
3. 仅当自动检查产生诊断，GPT OSS 才会用 agent-loop.md 和 home-bindings.md 修一次同一份源文件。类型报错附定位到的标识符，几何检查只推导可静态确定的坐标，动态表达式不能证明。预检产生的类型标注必须严格检查通过且编译为字节完全一致的 JS 才能使用。可用稿的优化失败则保留原稿。没有合格稿时保留原来的桌面。

最多三次请求，共用 35 秒预算。签名前仍检查请求是否有效。过程不调用 Codex，也不把生成时的自查当作可见性或交互验收。开机问答和桌面局部编辑仍走原路径。保留 OS 服务访问，设计规则不定义能力白名单。

默认 LIVEOS_UI_QUALITY=fast 使用原生成和局部编辑循环，适合要尽快响应的场景。reviewed 适合整屏新建，复用原有 GPT OSS 个人连接和本机 Codex 的现有个人登录。首次安装编译依赖请按前面的方法完成。

reviewed 用同一份 references/document.md 处理所有新桌面。GPT OSS 先写 MDX，编译器和类型检查器给出诊断。随后通过本机 Codex CLI 独立复审一次，查看本次任务、初稿与诊断，不发送录音、账户密钥或设备截图。该步骤有额外延迟和个人账号用量。复审不通过时只允许再改一次，失败或请求过期时保留现有桌面。控制器在临时空目录中工作，不负责发布。检查过的 TSX 仍走原有签名通道。该步骤以源码判断设计，不代表已完成视觉实测或真实点击。

新增需求不必设定页面名、排版、固定数量的组件或业务类型。每次交付独立核对初始与操作后的可见内容、数字、状态、恢复路径和系统入口。允许有意的简约布局。时间、图表、比例、选择、表单、主题与 SVG 是可组合的原语。脚本和技能中不保存任何演示成品作为默认页面。

## 单次生成

在已配置个人模型连接的开发工作进程中，指定 LIVEOS_UI_MODEL=gpt-oss-120b、LIVEOS_UI_FORMAT=mdx、LIVEOS_UI_QUALITY=oneshot。仅适用于新建整屏主桌面。初始问答和已有文档编辑仍按原路径。fast 与 reviewed 原入口保持可选。

每个新建桌面版本通过 single_pass.py 发送一次请求。系统规则取自 haipro-live-os/references/single-pass.md，示例取自同目录 studio-example.mdx。示例占用输入 token，展示用法，不下发给安卓。模型直接写完整 MDX，执行前调用既有编译器与宿主类型检查。仅去掉整篇代码围栏与外侧空白。预检要求修订时此次生成失败，不调用编辑器，不进行 Codex 复审，也不把静态检查当作交互验收。实测见同级 live-skydive-avd 说明。
