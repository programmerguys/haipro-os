# LiveOS 模拟器语音编辑验收

只在 LiveOS_RN_Onboard 的 emulator-5588 上测试。屏幕和语音来自隔离的合成测试夹具。模拟器和 Mac 共同运行这套测试，设备没有独立编译和发布。

## 从语音到画面

1. build.sh 从本地 Git 对象 228cd25b 提取 Ricky 的 SkydiveAgent、SkydivePeer、SkydiveCommands、PanelAsk.Write 等文件。保持原有的 macOS 命令执行主机协议。临时副本将客户端标为 Android 并移除上游 Mac 客户端的版本声明。上游仓库保持原样。
2. 应用通过自己的设备授权获取个人订阅，使用 Android Keystore 存储凭证。Bridge.authorize 只把用户发起的挑战交给内存中的官方登录页回调。active_account.py 调用 Codex 的 account/read 核对当前个人账号，不读取凭证。身份不一致或未登录会直接失败。
3. Android 通过限时前台服务保持短时 WebRTC 连接，Home 在前台。媒体来自测试画面的截图和按实际时间输入的 48 kHz 单声道 S16LE PCM。禁用麦克风。此模式下 SDK 的 bytesRead 是零，SDK 会将回调缓冲区的完整容量交给 WebRTC。发送新画面、确认音频能量和包数增量后，只有服务实际发回的面板编辑请求能交给编辑器。
4. 编辑器获取当前可见文字、位置和现有 TSX。Mac 上运行的 GPT OSS 文件编辑循环有三轮上限。对当前深色 LiveKit Surface 中单行文字的颜色做一次局部检查，低对比度会反馈给模型。该检查无法覆盖所有自定义背景和跨行样式。
5. 激活热更新后核对构建、进程和屏幕。以最后一个有声块到录屏首个匹配新页面的帧为总时间。录屏时间来自 Android 画面时间戳，无法恢复时仅报告上界。登录、启动、预热和取得初始界面不在此区间。

## 本机复验

依赖已有的热更新测试环境、个人 Cerebras 测试额度和本地 Android SDK 与 WebRTC 构建缓存。build.sh 只构建。测试 APK 不申请麦克风权限。每次使用新的输出目录。命令从本目录执行。

```bash
SKY="$PWD"
WT="$(git rev-parse --show-toplevel)"
ROOT="$HOME/haipro-os"
Q="$ROOT/out/live-onboard-qa"
FAST="$Q/cerebras-live"
WARM="$FAST/warm"
P="$Q/cerebras-speech/.venv/bin/python"
export PYTHONPATH="$FAST:$WARM:$WT/system/assistant/tests/live-onboard-avd:$WT/system/assistant/tests/live-voice-edit:$SKY:$Q/cerebras-speech"
cd "$WARM/skydive-loop"
"$P" -B -m unittest test_bridge test_preconnect test_preview
LIVEOS_QA_FIXTURE="$PWD" node --test "$SKY/project.test.cjs"
"$P" -Bu "$SKY/bench.py" "sky-$(date +%s)" color-spoken.pcm --isolated --stream
```

--isolated 挂载 base/ready.tsx，并在退出时恢复原引导页。fixture.py 验证文件归属和已激活构建。--local-asr 是单独的 Zipformer 对照实验，接受 color.wav，直接指定面板意图。两条路径不会互相回退。

## 预连接和流式预览

独立远端测试默认开启流式预览，也可用 `--no-stream` 测原发布路径。准备阶段先核对合成测试桌面与 base/screen.png，再送出实际截图，发起 WebRTC 握手。只有确认 SESSION_CREATED、CONNECTED、视频帧和 READY 后才允许同一连接接收 PCM。说话前再次核对画面。单轮等待窗口约 29 秒，有限时前台服务，不是常驻监听。RTC 音频和面板指令验证通过后立即开始编辑，同时等候会话结束。缺少 DONE 不会发布。

模型的每个完整 edit 都针对本轮同一份 TSX 定位。project.cjs 自动从初始代码识别直接渲染的静态 Label/Text 和 Metric。桌面初始化时为这些节点编译临时绑定。仅当其余结构相同时，预览派发静态文本、数字颜色或字号。preview.py 与 preview.tsx.inc 在此测试模拟器中使用短时的应用私有缓存和 40 毫秒轮询。与最终检查一致，深色背景上不清晰的颜色会给出同色系提亮建议，用户指定色号优先。预览不运行候选脚本，正式源码仍完整检查、编译、签名和切换。改布局、表达式、事件逻辑或无法可靠定位时等正式发布。中断或失败会关闭预览，夹具退出时恢复原始桌面。当前入口仅用于隔离的模拟器验收。

三轮改色原始记录在 skydive-loop 下的 stream-01/01、stream-02/01 和 stream-02/02。最后一个有声块到预览为 1445、1718、1439 毫秒，到签名代码首帧为 3839、4918、4571 毫秒，激活确认另记。每次的加载和网络时延不同，原测试只测过一次。stream-04/01 的标题和颜色实测可直接读录屏第 2、3 帧，两帧分别在说完后 2160 和 2173 毫秒。自动计时程序对第 3 帧取接收上界 2218 毫秒。预览缓存写入回执本身不能证明画面变化。

## 初版单次基准

成功样本保存在 warm/skydive-loop/live-rtc-04。第一次有声输入结束后，458 毫秒收到面板编辑，660 毫秒进入编辑器，7,975 毫秒看到变蓝的数字。独立的 WebRTC 建连耗时 3,059 毫秒。模型编辑两轮，最终只改动 GeneratedDesktop.tsx 第 124 行。结果是一次模拟器测试，包含 Mac 端的编辑与发布。原始录屏、计时、回放和代码差异见 01 子目录，恢复证据见 fixture/restore。

## 从空白页面开始生成

`create_live.py` 为从零创建独立工具提供另一条入口。它与现有应用的文字和颜色预览分开，不运行预览程序，不执行不完整代码。空白桌面只有深色背景、原有应用入口和通用依赖。每次挂载使用新状态域，后续热切保持同一状态域。empty.tsx.inc 和初始截图均有校验，采集内容与空白页不一致时不发送。构建和签名使用现有 QA 工具，不接触其他模拟器及真机。

仅在上节的测试环境和目录使用。为每次调用选择新目录。第一条命令用真实的预连接和语音运行，第二条只重放第一条收到的各版源码并点击，绝不把操作回放当作生成时延。

```bash
"$P" -Bu "$SKY/create_live.py" new-program --voice zero-pomo.pcm
"$P" -Bu "$SKY/create_live.py" verify-program --check-from new-program
```

1. 第一轮根据 Skydive 发回的请求创建主操作。输入不包含旧工具源码。页面经校验、编译和签名切换，确认活动构建及进程后，把正在运行的真实代码作为下一轮上下文。
2. 下一轮 SSE 响应允许两份可独立加载的完整 TSX。中间版本以独立的一行 `// @live-next` 结束。完整分段到达后进入串行发布队列，生成器可继续收取后续内容。最后一份代码必须等到正常结束信号。输入只允许原有通用库。完整版本均须经过预检；每个阶段至多修正一次，最多两次主生成和三次报错修正。检查失败的候选不下发。中间阶段若不适用可以跳过，首版或最终版本失败则整次验收失败。拒绝未提交的跨版本进度和不同进程之间的比较。
3. 正式测量以最后有声块为零点，分开记录首个完整代码段、提交、原生首帧与录屏首个匹配帧。渲染通过屏幕变化验证，不按模型 token 计时。阶段无可区分像素时不声称出现新画面，无法辨识安卓时间标注时报告接收或截图上界。首版初次上屏与后续版本绘制时，网络、模型、编译和设备调度都可能波动。
4. 交互回放必须从验证过且已还原的输出中按哈希读取相同代码，触控前核验前台。当前 device_checks.py 专门验收 25 分钟专注、5 分钟休息的番茄钟。计时进度由生成的程序自行保存，验收程序只读界面并执行触控。换一种工具需另写该工具的行为验收。
5. `summary.json` 给出过程和验收结果，`stages.json` 保存逐帧判断与校时误差。编号目录包含候选、通过检查的 TSX、签名激活回执和实际截图。检查 `ok`、`restored` 和最终画面，三者含义不同。失败时自动退出并恢复原有引导界面。

这是带状态的分段代码热更新。通用控件之外的自定义组件、布局和事件处理均来自生成代码。该入口仍在模拟器验收工具内，尚未接入正式用户桌面。

## 说话中途补充需求

在隔离模拟器从空白桌面创建时，用 `--early` 开启逐轮引导。普通编辑入口保持原行为。测试使用 build.sh 编出的模拟器 QA 包、合成 PCM 音轨和真实 Skydive 连接。客户端没有麦克风权限。交互复验需安装 probe/build.sh 产物，测试后卸载 org.haipro.liveos.stageprobe。

在上文的 skydive-loop 目录执行，每次使用新输出目录。第二条命令只看记录。第三条按源码哈希重放所有实际上屏的版本，只点击和读屏，不请求模型。

```bash
"$P" -Bu "$SKY/create_live.py" steer-run --voice steer-one.pcm --early
"$P" -B "$SKY/steer_timing.py" steer-run
"$P" -Bu "$SKY/create_live.py" controls-run --check-from steer-run --check-actions timer
```

* 发送非零音频后，Android 将说话结束前的写面板请求作为 PANEL_PARTIAL 传入。只去掉相邻重复，最多 4 次，保留从红改绿再改回红的顺序。最终 PANEL 在语音结束并通过音频验证后产生。短句可能只有最终请求。
* `steer.Voice` 在同一把锁下记录指令和领取批次。模型一次处理一个请求。等待模型期间到达的补充按顺序合并进下一次请求，连同刚生成的完整 TSX 一起发送。模型按提示保留独立的补充，冲突时优先听后一句。已经发出的推理请求本身保持不变。草稿生成超时后，未实现的要求仍跟在最近一份成功生成的源码后。说话期间至多发起 3 次模型调用，包含最多 1 次草稿修复。之后到达的补充与最终指令一起交给模型，完成稿另有 1 次修复机会，单次会话最大 5 次。该上限是本地实验策略。
* 发布与生成并行，发布之间串行。所有上屏源码必须独立通过检查、签名、构建和进程核验。语音引导模式的草稿和最终版都经过 early_guard.cjs，限制外部调用和非交互写入。它只做静态预检。交给发布端前若收到更新指令就跳过旧稿。仅当首屏还空白、只有一次新补充且原句只插入了一个可识别的数量时，允许展示这份仍在校验的首稿，检查全部通过后才会提交。后续指令照常生成。已交付的签名更新可能仍短暂可见。最终提交前必须等到 DONE 并核对音频和最终请求。源码相同时沿用现有构建。退出、取消和异常都由夹具恢复原桌面。
* `steering.json` 记录指令抵达、领取、请求、首段代码、完成的时序分析，不保存指令正文。wait_ms 从主机接到补充算到发起后续请求，handoff_ms 只算两次请求之间的间隔。核对 base_reused、consumed_next 与 max_parallel。无重叠样本无法证明中途接收能力，工具会报告 no_observed_overlap。时间与哈希不能验证模型是否正确理解语义。
* `summary.json` 的 speed 分别列出开口至首帧、话音结束至首帧、话音结束至最终画面和最终验收完成。相同代码沿用已经显示的首帧时间。负数表示画面在最后有声块前出现。仅高可信录屏时钟且语音、生成和发布顺序完整时才标记 pre_end_frame。另看原视频确认首版之前有无闪屏，stages.json 的 blank_frames 仅检查首版之后的帧。

### 降低第一版等待时间

* WebRTC 预连后，在语音播放期间提前进行一次到 Cerebras 的 TLS 握手。仅在 Skydive 发来有效请求后发送模型输入。连接只在本次会话内串行使用，响应已完整读取、没有协议错误且空闲不超过 5 秒时才能复用。失败的 POST 不会自动再次发送。每轮记录 effort、warm_connection、sent_ns、headers_ns、first_token_ns 和 completion_ns。模型 HTTP 错误仅记录状态码。
* 低推理强度曾经给出空初值或漏掉时钟更新，首稿和完整稿现在都用 medium。首稿只发送首屏所需的 API、设计和交互要求。首稿直接交付可操作的 RN 源码。预热的 Node 进程对每个候选创建独立的语法树，原文件和规范化后的文件都须过检。检查器退出、回应越序或超时会中止。检查时间包含类型检查，不能用语法树处理时间单独代表全部检查。
* 如果同一条流式指令在语音结束前已开始，却到结束后才进入 ready 状态，则拒绝将它当作最终请求并等待后续指令。此分支会记录 CROSSED_END。没有该事件不能声称该分支已经在本次实测中触发。Skydive 只提供面板指令，无法从指令发回的时间推断每个词都已被正确理解。
* 为减少测试界面占用时间，先完成模型连接所需的本地授权读取，再挂载空白页。恢复时如设备明确报告回滚且当前已提交的版本确定属于本次测试，允许在持有写锁的情况下重试一次原桌面恢复。版本未知、属于其他会话或有未完成更新时不自动覆盖。
* 检查结果时读取每版的 worker_check_ms、segments、stages.json 以及实际控件。出现 ROLLED_BACK、按钮缺失或跨版本操作失败都不得作为有效提速结果。机器负载、语音路由和模型推理的波动都会改变时延。

### 一次实测

steer-01 使用 9.550 秒设备语音区间，Skydive 送来 4 次中途补充和 1 次最终请求。两次补充在生成期间抵达，分别等了 122.673 和 118.622 毫秒才发出下一次请求。第一处已开始接收代码，第二处还在等首段输出。前两版跳过发布。红色版在说完前 1.518 秒出现，绿色版在说完后 1.358 秒出现，加时和重置按钮在说完后 3.760 秒出现。同一进程，录屏时钟误差约 24 毫秒。steer-01-controls 单独重放相同的 3 版源码，确认热切时倒计时继续、暂停后加时及重置。未测试归零后加时。以上为预连接后的单轮样本。

### 首帧优化后的一次复验

sprint-12 与上面的 steer-01 使用同一份 steer-one.pcm，录屏从开口时刻对齐。最后一轮首条指令在 2.090 秒到达。第一稿源码约在 3.00 秒写完，4.763 秒看到 25:00 和开始按钮，距离话音结束还有 4.589 秒。第二次提交没有像素变化。薄荷绿出现在话音结束前 0.615 秒，两个新按钮在话音结束后 3.122 秒出现。Android 录屏校时误差约 23 毫秒。同一 PID，未发现回退或空白帧。5 条指令分 4 次模型调用消费，没有在模型输出期间收到补充，steering.json 的 no_observed_overlap 需保留。

sprint-12-controls 单独重放完全相同的 4 版 TSX，第一版开始后读数 24:57，跨三次更新后仍在走，暂停 24:33，加时后 25:33，重置为 25:00。未等到自然结束，最终稿的过期分支会重新显示配置时长。此结果只覆盖当前的短时操作。夹具已复原并核对激活版本。

本轮共 12 次开发试验，7 次录完整段，5 次未完成。早期版本出现过缺重置、未持久化启动时间、显示 00:00、秒与毫秒混淆、无实时更新、模型接口失败和热切超时。sprint-05 首次恢复也遇到超时，随后在确认仍停留本轮空白版本后成功恢复，证据在 fixture/recovery-1。各轮之间有代码和提示词变化，不能当作同一版本的重复测速或据此承诺稳定时延。

### 签名和发布的分段验收

空白桌面测试随夹具临时挂载 live-desktop-session.mjs 和 live-overlay-signer.py。进入前检查原始文件，退出时对照本次挂载的字节恢复，遇到其他会话的改动则停止覆盖。交互重放继续核对每份源码和实际激活版本。

1. 桌面代码检查与发布在同一 Node 进程中复用 TypeScript 程序。只读预检使用带序号的 reviewSource 请求，不能提交代码。发布时再用源码重新检查。第一轮设备读取在写锁内启动，与复查并行，二者都结束才允许替换源码。
2. 每个测试会话启动一个签名子进程。只复用发布 CLI 的加载和本机 OpenSSL 能力探测。每次重新读取密钥、核对权限和基础包、签名。签名后重查设备、前台、PID、活动版本、序号和源码。仅 emulator-5588 的签名增量使用单次 ADB 写入，传输摘要覆盖整份包，只有校验通过才移入更新目录，清单最后生效。仍由设备验证签名和回滚索引。
3. receipt.json 中 host.inspectAndCheck 包含 worker_check_ms，两项有重叠，不能相加。host.buildAndSign 包含构建和签名，host.recheck 是投递前复查。ms.deliver 是传输耗时。ms.total 到设备回执，不能视作画面已出现的时间。精确显示时延要核对 stages.json 的高置信度首帧。比较两次相同源码重放时要核对顺序及所有源码哈希，另列各次负载。
4. 处于一次输入的修复上限时，失败原因跟随同版源码进入下一次真实需求。失败原因不会凭空增加模型调用，也不会关联到其他版本。

本机检查沿用上文环境变量。以下离线测试使用隔离数据，不使用真实密钥。

```bash
APP_SRC="$WT/system/agent-app/scripts"
node --test "$APP_SRC"/live-{hotpush,desktop-session}.test.mjs
LIVEOS_QA_PUBLISHER="$Q/snapshot/flavors/haipro/ota/hot-bundle-publish.py" python3 -B "$APP_SRC/test-live-overlay-signer.py"
"$P" -B -m unittest test_desktop_review test_empty_fixture test_steer
```

### 发布优化复测

记录在 skydive-loop。sprint-12 和 pipe-06 均从第一块有声数据开始，按 Android 帧时间对齐，统计第一份实际显示的程序。按同一个设备时基重新计算，公式为首版 ms.visible 减 ms.source。结果分别为 1744.54 和 1422.23 毫秒。第一条可用指令分别为 2090 和 2353 毫秒，首个可用画面为 4763 和 4889 毫秒。全部按钮分别在语音结束后 3122 和 3936 毫秒显示。两次启动时的一分钟负载分别是 30.84 和 36.01。没有达到从开口到可用 3 秒的目标。

pipe-06 共 4 个串行模型请求，5 条输入均被使用，两次补充到达时前一轮都还在等待首段代码，分别等待 126.57 和 320.03 毫秒后交给下一轮，已继承前一版源码。pipe-06-controls 重放相同的 3 份源码，操作及跨版本计时检查通过。未实测自然倒计时结束。录屏版本的归零后加时未清除过期截止时间，后续检查已可识别该种写法。pipe-07 的初稿通过了预检，但设备状态复查失败，未完成全程。其他实验中 pipe-01 与 pipe-03 发生超时回滚，pipe-02 在语音前超时，pipe-04 没有提前显示，pipe-05 首帧为 4780 毫秒。

中途曾用上轮的 4 份完全相同的源码重放，sprint-12-controls 与 sprint-12-pipe-replay 的签名中位数分别是 238 和 68.5 毫秒，投递到确认的中位数为 2216.8 和 2425.6 毫秒。第二次在较高负载下运行，某次设备复查长达 1629 毫秒。这次对照早于合用检查进程，不能当作整套改动的因果结果。

## 两段语音驱动的跨应用桌面演示

仅在 LiveOS_RN_Onboard 的 emulator-5588 运行。演示来源为 [云旅](flight-source/README.md)，独立的无网络、无账号 Android 测试应用，内部只有演示行程。它没有提供行程 API。该试验没有读取携程真实订单。请勿把个人订单、身份资料或任意第三方应用屏幕送入这条 QA 连接。

1. 在上面的 PYTHONPATH 与 skydive-loop 环境中使用本目录 build.sh 生成的 skyqa.apk，安装或原地更新到有本人授权的 QA 设备。另需分别构建并安装 flight-source、[flight-probe](flight-probe/README.md) 两个子目录的 APK。用自己构建的独立样例前核验签名与权限；journey.py 的 SOURCE_SHA 锁定实测的演示应用包。构建字节不同则人工检查变更后再更新测试摘要，不能直接跳过检查。
2. journey-home.tsx.inc 是起始桌面，只展示本机时间和已安装的常用应用，不含任何机票数据。Skydive 通过 WebRTC 查看这块隔离屏幕，输入是真实时间播放的 48 kHz S16LE 单声道测试音轨。第一句请求找机票。远端发出的打开或点击指令由主机对照前台和当前控件实际边界执行；每次成功才回传更新的画面。探针只读，主机仅操作已核准的样例控件。路由不能调用真实订单或支付。
3. 只有读到可见的机票详情、逐项验证字段和时长、画面确认交付、第一段音频发包完成，才允许客户端在原有连接播放第二句。它请求把机票放到桌面。Skydive 返回正式 PANEL 后，主机提交这条指令和来自可见控件的事实给 GPT OSS。模型写完整 RN 程序，最多三次请求，允许针对缺字段、排版或类型检查失败进行修复。没有预制的最终界面。生成程序经类型检查、入口检查、签名和版本核对后热更新，清单点击为独立的自动化测试。
4. 在 skydive-loop 下运行以下命令。每次使用一个新目录。第二个 JSON 文件仅作为云旅的测试输入传给 Android，绝不直传给模型；两条语音使用相同的文件。应比对最终截图、源码、音频摘要、visible.json 与激活回执，不能只根据脚本退出码验收。

```bash
"$P" -Bu "$SKY/journey.py" journey-run --first flight-lab/look.pcm --second flight-lab/place.pcm
"$P" -Bu "$SKY/journey.py" journey-other --first flight-lab/look.pcm --second flight-lab/place.pcm --sample flight-lab/alternative.json
"$P" -B -m unittest test_journey test_nav_bridge test_preconnect test_empty_fixture
```

录屏从第一句开始，保留等待、切换和交互过程。summary.json 的 actions 记录 Skydive 产生的导航请求，interactions 单独记录主机按可访问性控件执行的清单测试。需要 tested_checklist=true 再核对清单状态及返回截图。若自动识别 Android 的画面时间失败，只报告接收上界或人工读帧并保留原始数据。任何错误均应回读原桌面的恢复回执、前台与激活版本。成功后同样恢复进入演示前的桌面。

## 整屏桌面复验

语音通道里的 PANEL 表示一次命令交付。用户要求重做主桌面时，journey.py 从内建 haipro-live-os 的 references/os-design.md 读取 Common 和 Home，结合可见行程、原有收藏入口和此次要求发给 GPT OSS。模型收到当前收藏的包名与显示名，初始桌面的 JSX 不随提示词发送。布局、视图和交互由模型写入 GeneratedDesktop.tsx。journey.md 只负责此次回归的内容和可核验操作。

桌面直接取得运行时应用目录、应用启动、应用抽屉、持久化数据、系统壁纸与原生接口。系统提供的 Shortcut 也接受动态包名。收藏列表用于保留原有习惯，不决定访问权限。系统权限遵循设备授权。编译、签名、切换和恢复仍由宿主完成。自动测试只操作模拟器和演示订单。

模型可以在一份 TSX 的 JSX 子元素之间写入 `{/* @live */}`。home_stream.py 在流还未完成时调用 jsx_prefix.cjs，只补齐当前 return 中打开的 JSX 和函数尾部。子树必须能独立通过 TS 和宿主检查。整页先完成时，省掉中间热更新。summary.json 的 stream.result 会区分 coalesced、published、no_boundary、prefix_incomplete。仅当第一阶段真实画面时间早于模型完成时才能称为边写边显示。交互仍需额外实测。

复核 summary.json 的 fields_seen、tested_checklist、shortcuts_seen、app_roundtrip、retained_check 和 restored，并打开 itinerary.png、checked.png、app-open.png 和 resumed.png 对照。仅有代码通过或热更成功不能证明交互通过。

## 增量生成与整屏 MDX

在同一测试目录执行上方 journey.py 命令，追加 --mdx。生成器根据真实可见资料先写可交互文档，选择一个 JSX 边界并留下注释。首屏签名生效后，宿主立即向 GPT OSS 发送第二次生成请求，只补入未交付的内容。保留首次输出、完整文档和两次实际下发的 TSX。宿主不会添加固定工具栏、时钟或应用图标。初始桌面的快捷方式只作为用户偏好提供。选择状态由设备保存。--progressive 可独立复验 TSX 对照链。

在首屏生效后，自动客户端对实际可访问性树中的两个控件点按。安卓端采集执行点按的前后时间。模型网络读取和补全发布不等待交互测试。相对第二段语音结束时间，stage_frames.py 和 overlay_time.py 从 Android 原片读时钟并对照两次真实截图。summary.json 的 first_after_end_ms 为首屏时间，visible_after_end_ms 为补齐后的时间。记录录屏上界时必须披露。overlap 表示至少一次完整点按落在请求发出与收完最后一个内容片段之间，tokens_overlap 则要求点按发生在首个和最后一个内容片段之间。只有看到选中状态才能证明点击反馈。不得把第二段编译期间的点击记作模型仍在输出。应用切换后回读所有行程信息与进度，失败时不计为通过。

## GPT OSS 单次整屏测量

按上方相同的 QA 环境与测试账户运行。只操作 emulator-5588。工作目录为 skydive-loop，选择新的空目录名。

    "$P" -Bu "$SKY/oneshot_home.py" run-name --batch demo-holdout

可选 cases、fresh、final、demo-holdout 四份输入清单。相同命令重新执行使用当前版本的 Skill，不能代替历史实测。每份清单包含五条互相独立的需求和人工验收条件。只有需求文本与统一语言设置进入模型。请求开始前固定清单和 Skill 摘要。每题唯一一次调用使用已预热的正常连接；失败保留记录、停止该题，不重发。每次响应交给独立 MDX 编译器、类型检查、签名与热更新流程。结果目录保存请求计划、原始 MDX 首稿、计时与激活回执。只在合成测试数据上开启这些文件记录。

时间起点为完整文字需求进入单次生成函数。模型耗时包括网络与输出接收。首屏以连续录屏上能跟最终系统截图匹配的最早画面为准。使用 Android 画面自带的时间戳换算，时钟误差估计和检测置信度逐条保存。接收时间只能作为上界，无可辨认画面就留空。编译或检查失败的样本保留在分母，不填虚构的上屏时间。登录、主机预热、语音和请求间的排队不计入。重新载入验证操作时必须核对原程序与二次加载文件的摘要完全相同。

## GPT OSS 整屏设计实测

在同一个隔离 QA 目录和 Python 环境里执行 "$P" -Bu "$SKY/loop_home.py" art-run --plan "$SKY/loop-new-cases.json"。只用模拟器 5588 和合成测试数据。第一轮生成专属视觉组件，第二轮完成整份 MDX，若有问题最多修订一次。只把题目的 request 放入生成上下文，test 单独用于验收。编号目录中保存原始设计、各次源码与签名上屏证据。核对 summary.json 的 complete 与 restored，逐条核对发布的 MDX 摘要。以第一轮开始到 Android 匹配画面为首屏时间，包含生成、检查和发布。预热、题间配额等待、语音识别与额外的点击测试另计。失败和时间上界单列。

## Skydive 派发到 agy 和 GPT OSS

沿用本目录开头的 QA 环境。桌面与 Skydive 在 LiveOS_RN_Onboard 的 emulator-5588，agy 在独立登录的 LiveOS_Onboard_Agy 的 emulator-5576，主机持有 MDX 版本、调用 Cerebras、编译和签名。仅用于两台授权的开发模拟器。请保持二者的 QA 环境与现有登录，使用合成语音和合成画面。

    cd "$WARM/skydive-loop"
    "$P" -B -m unittest test_skydive_dispatch test_agy_home test_oss_tune test_bridge
    "$P" -Bu "$SKY/hybrid_audio.py" speech-input
    "$P" -Bu "$SKY/hybrid_home.py" home-output --audio speech-input

输入和输出目录名须为全新名称。可追加 --cases cats orbit 选取题目。准备音频用本机 Tingting 和 ffmpeg。音频计划只描述需要朗读的内容，原题 test 字段和期望答案不会发给 Skydive 或任何写代码的模型。把新的自然语言任务放在语音中即可，不需要指定模型。

一条语音对应一次短 WebRTC 连接。Skydive 读当前模拟器截图并接收 48 kHz 合成语音，返回写入请求。部分指令不改代码。语音桥确认真实出站音频、结尾、PANEL 与 DONE 后，DesktopSession.dispatch 消费该次最终请求。Skydive 返回的语义可能与原话有偏差，可对照 plan.json 与 summary.json 中相应的 panel。分派决策在主机桥接端执行，不改远端协议，也没有第二个路由模型。

新建空白文档、重构或不明确的任务由 agy 负责。已有文档上明确的局部调整优先走 GPT OSS。后者只在已提交的源文件上产生唯一定位的局部替换，若首个补丁存在重复或无法定位的锚点，第二轮在同一份源码上使用带编号的局部行范围。其他可修复问题只携带诊断重试一次。仍不适用则升级到 agy。配额或连接错误不会触发未经说明的模型切换。整屏和微调都编译为原生 TSX，严格检查后走同一条签名热更新链路。串行写入，只有 Android 确认提交才推进版本。每个独立的题目重新回到同一初始桌面，题目内连续语音共享源码，未把案例名或轮次作为选择模型的依据。

指标使用同一次录屏的设备时钟。sky_ms 表示最后一帧有声音频到正式 PANEL。dispatch_ms 还包含等待 DONE 和主机接收。model_ms 包含全部执行器往返，含失败尝试。timing.first_ms 是语音结束到 Android 可见的首个匹配画面，不把热更新提交回执当作首帧。首次建连和朗读不计入，未匹配画面时只能列时间上界或缺失。微调若改变隐藏行为，需实际触摸后才能证明是否生效。只有独立的应用数据才能跨热切换保留，不能根据源码连续性推断临时 React 状态都保留。

实验目录保存合成指令、设备截图、录屏、真实源码、各版本摘要与签名回执。发布前核实同一题的前版 mdx_sha 和下一版 base 一致、各步构建不同、进程一致，排除截图或源码里的敏感材料。脚本退出后核对 restored 和设备 active slot。原有快速演示、单模型与开机引导入口不受该实验影响。

要仅重测微调，保留首次实验目录并换一个空的输出目录。命令如下。

    "$P" -Bu "$SKY/hybrid_home.py" retest-output --audio speech-input --from-first home-output --cases orbit mix
    /usr/bin/python3 -B "$SKY/hybrid_playback.py" home-output 02 speech-input replay-02.mp4

--from-first 只使用已恢复的实验目录。脚本比对 agy 原稿、重新编译的 TSX、上次签名构建回执三者，任何差异都会中止这次回放。如果编译器已发生影响产物的变化，请另开实验。重放此前相同的语音，Skydive 输出的意图允许有变化。录屏采用未加速的 Android 时间轴与实际 PCM，去掉顶部的调试时间戳。不要因为存在可播放文件就推断页面发生了可见变化。未发现可区分画面时须另附操作验证。

## 账单上的交互式悬浮标注

使用隔离的 emulator-5588 和合成账单。Skydive 从测试语音和当前画面决定操作、文案、归一化坐标、颜色和形状。Android 绘制叠层开关、统一黑白胶囊和抽屉外框，Mac 按设备端选定的生成方式向 GPT OSS 请求 MDX。修改人数、选择账单、勾选等业务逻辑由生成的 RN 组件处理。报销只在本地标记。

float_runtime.guide_for 共用 float-js/mini-app.md 的交互与设计规则。每份请求加载同一份 primitives.json 样式词汇。设计系统不决定控件的数量、次序、对象关系、数据和动作。single-tool.md 描述单份源码接口，多工具另加 author.md 说明各自状态边界。分两次提交时沿用 stream.md 和 append.md。

#### RN 控件与内置交互

浮窗按 Taku Feed / Panel 的 Checklist、SegmentTrack、DeviceControls、Comparison、FlipCounter、ListRows 和 MetricSummary 等视觉与交互资料做原生适配。没有引入 WebView 或整个业务页面。组件注册表 float-js/components.json 同时服务于 MDX 预检、流式识别和生成手册。controls.js、readouts.js、tools.js 与 discovery.js 复用可观测文本与按钮。transitions.js 提供历史和数量约束。

带 local 标记的控件自带动作，不要求模型额外声明点击处理器。ChoiceSet 支持限选和清空，Accordion 允许一项展开，CardDeck 把翻面、换张、进度分开。HistoryStepper 提供撤销、重做、分叉和复位，百分比以当前值和最大值算，最小值只影响可调范围。QuantityList 提供单价、共享数量上限和重置。ScoreKeeper 同步双边计分。StepControl、TaskList、SegmentedControl、SwitchRow、FlipCard 省略回调时保存本地状态，原有受控用法仍支持由 usePage 管理共享状态。

模型只需传入事实和配置，视图树、布局与组合仍由模型决定。自带状态的组件在已显示的子树中保持类型和位置，追加内容不应更换已显示的 key。下例仅展示写法。

    export function usePage() { return {} }

    <View kit="inset">
      <ChoiceSet options={["陶艺","绘画","木工"]} max={2} clearable />
    </View>

ToolGroup 接受每组独立的 provider 和 one_shot 参数。默认路由保持原有值。显式选用 deepseek_flash.Flash() 时使用官方 deepseek-flash；tunnel_port 仅用于已配置的本机回环网关。调用方提供所选提供方的认证信息，不混用账号。one_shot=True 会在预检失败时返回 FIRST_PASS_REJECTED，不会发起修复请求。检查报告内的 reported_model 和 calls，再分别核对未改动的源码与模拟器交互回执。

#### 原语与预检

在原生 View、Text、Pressable 上用 kit 指定空格分开的样式词，或由状态在字符串之间做条件选择。type 规定文字字阶，paint 在文字上表示前景，在其他节点上表示底色。shape 和 flow 只作用于当前节点。按书写顺序叠加，显式 style 优先，按压反馈仍由原生宿主负责。编译时展开为原生样式，不生成新的节点、绑定或业务逻辑。改动该词表和编译器后重启编译进程即可。改动 float-js/index.js、任一 RN 控件模块、transitions.js 或 components.json 后需要重建 prefix.js，包括单工具计时路径所用的副本。

编译器在 TSX 预检前可修正完整 hook 与 JSX 间的分隔符、存在唯一返回字段且未被局部声明遮蔽的引用、可推断的参数与集合类型、误放的文字内边距，以及能确认背景色的原语前景反差。禁止凭空补齐事件、业务结果和未声明字段。每个前缀和最终稿仍走原先的类型、载入与视觉检查。编译回执中的 components、primitives 和 fixes 分别表示实际引用的组件、用到的样式词与自动修正。首次请求失败后若更新编译器，需留存原回执并把后续运行标记为原稿回放。模型重试、手工改稿不得计为首稿。

入口外形和颜色由宿主统一，内容布局由模型决定。两阶段路径先挂载可操作区，再把明细增量装入同一运行时。多入口由 tool_stream.ToolGroup 管理，按设备设置并发或按需启动。每个工具独立保留 React 状态。语音和画面理解使用 Skydive，DONE 后立即释放语音连接和端口，退出时强停并回查进程。

沿用上文的环境和工作目录。以下只准备测试构建，在隔离机上安装匹配的 skyqa、bill-source 和 floatqa 测试包后，按 float-host/README.md 临时授权悬浮窗。复用 skyqa 登录，保留应用数据。驱动会自己启动宿主。

```bash
SKY_BUILD_OUT="$PWD/float-qa/sky-note" "$SKY/build.sh"
"$SKY/bill-source/build.sh"
"$SKY/float-host/build.sh"
"$SKY/float-host/verify-package.sh"
node "$SKY/float-js/build.cjs" "$PWD/float-qa"
```

以下两次实际测试会使用模型额度。每次使用新的目录名，测试点击由 adb 完成。结束后恢复悬浮权限并检查 skyqa 的 stopped 状态、服务和端口。

```bash
"$P" -Bu "$SKY/aa_demo.py" split-run --touch-early
"$P" -Bu "$SKY/aa_demo.py" three-run --multi
```

只看已有结果可完全离线执行下面的回放。以 Android 的 SPEECH_END 和视频首个可辨帧计算时间，原始语音按最后有声采样对齐。首个控件可见、点击响应出现、整个面板可见分别记录。单入口检查 part、early_touch 和 panel_content，多入口检查 buttons_together、panel_content 和 first_tap。结合 report.json 中的 visits、widgets 和 calls 核对生成次数及复用。

```bash
cd float-qa
/usr/bin/python3 -B "$SKY/aa_playback.py" --align-end split-run split-run.mp4
/usr/bin/python3 -B "$SKY/aa_playback.py" --align-end three-run three-run.mp4
```

### 自由定位与账单验证

同一截图与同一语音可以重新输入。每次都由 Skydive 独立返回每个按钮的中心坐标。宿主只处理安全区、窗口可见性与碰撞，布局允许自然成列。驱动按动作名称和请求识别用途，按 Android 回报矩形做点击，不能根据纵坐标猜工具。若看到 CROSSED_END，说明同一条命令跨过了语音末尾，不能将它当成最终指令。悬浮模式下第一次遇到过早提交时，在收到音频验证回执之后才返回执行失败，允许对端再发一次新指令。FINAL_REQUESTED 只表示已请求重发，不能代替正式 PANEL。正式语音指令完成后先拆除转发、关闭连接并强停语音包，再等用户点击。验证 stopped_before_render 与 sky_stopped，并检查语音包无活动服务。

独立工具只接收生成上下文，模型需从可见事实提取常量。usePage() 无参数，ui 由编译器绑定。多入口不支持输出额外的 Markdown 正文。运行目录按工具保留 raw-N.mdx、预检输入、诊断、首次触发与回访记录。比较 raw_sha、mdx_sha 和实际载入的 bundle 摘要时注意阶段差异。独立工具最多生成三稿，仅编译预检失败时自动修正并保留每份原稿。完整流程需要全程核对画面和交互，尤其是第三个工具的可读性和首次来回切换的状态。

### 群聊 AA

chat-source 是独立的离线合成聊天测试页，包名 org.haipro.liveos.groupqa。没有微信接入、消息发送或支付能力。构建、安装后，原生消息文本、群成员名和三笔开销可通过下列命令回读。rows 的 x、y 记录实际气泡中心，只用于上下文。Skydive 先接收截图和人声输入，自行返回用途与坐标。按下入口后生成器只接收所选用途与同一屏的原始事实。模拟器上的试算不会改写原聊天。

    "$SKY/chat-source/build.sh"
    adb -s emulator-5588 install -r -t "$SKY/chat-source/build/chat-source.apk"
    adb -s emulator-5588 exec-out run-as org.haipro.liveos.groupqa cat files/visible.json

按上文准备相同的语音与悬浮测试环境，使用新目录名。以下命令会使用语音和模型额度。

    node "$SKY/float-js/build.cjs" "$PWD/float-qa/one-tool"
    "$P" -Bu "$SKY/aa_demo.py" group-demo --chat

默认只创建一个工具。需要测多个互不相关的工具时显式加 --multi。此时生成方式由模拟器里的「悬浮工具」设置决定。

### 点按生成一屏

aa_turns.py 在同一测试群聊上测 GPT OSS 或 DeepSeek 的连续交互。入口固定为“算账”，不唤醒语音。模型用 View、Text、自定义组件和 Next 创作当前一屏。Next 仅描述本次选择和语义。TurnSession 核对触点、可见控件、版本和序号，之后才提交当前状态、群聊、最近的点击和上一屏 MDX。等待期间保留页面并锁住重复点击。页面按轮更新，返回也需要新请求。仅网络连接与编译器提前预热。没有下一页的预取或路由表。

AAContext 仅支持 chat-source 这种显式四人分账措辞，使用整数分结算。RN 文本用本轮账本填充金额引用。编译检查能拒绝与当前状态完全相同的字面量 patch，无法判断任意表达式的业务意图。未通过预检时，允许一次针对当前屏的模型修复，仍失败就结束测试。log.json 中每轮 calls 都会保留实际请求次数。

在上面的测试环境准备好悬浮权限、测试 APK 和工作目录后，使用新的输出目录。--manual 等待用户点击，每次等待限 24 秒。省略 --manual 时，自动化脚本从当前可见按钮中选择操作。--turns 仅控制采样次数，不进入提示词。使用个人 Cerebras 额度，按上面的清理流程恢复悬浮权限、触点显示和前台应用。

不指定模型时使用原来的 GPT OSS。加 --provider deepseek 可直接使用 DeepSeek Flash，关闭推理模式。仅在使用已核对的个人回环网关时追加 --flash-port 和端口号。由调用方用标准输入管道传入对应的凭据，不写入 argv 或日志。报告中 model 是请求路由名，calls 的 reported_model 是响应模型名。两条路径共用 float-js/turn.md。变更已有选择时追加 turn-update.md，模型提交针对上一屏 MDX 的文本替换，应用后仍走完整编译与校验。片段匹配失败或源码预检失败时允许本轮重新生成一次完整页面。纯查看可重新构图。Next 可直接包裹自绘的 View 和 Text，流式预览等整个触点写完再开放。群聊中的已知价格和弹层内的金额使用同一套字段。原始请求保存在 original_request 中，发送给模型的是同一笔费用的引用。金额重复且无法唯一定位时保留原文。

    node "$SKY/float-js/build.cjs" "$PWD/float-qa/one-tool"
    "$P" -Bu "$SKY/aa_turns.py" group-turns --prefix "$PWD/float-qa/one-tool/prefix.js" --manual --turns 5
    python3 -B "$SKY/turn_timeline.py" group-turns
    TAP_NS=$(python3 -c 'import json; print(json.load(open("group-turns/log.json"))["turns"][0]["tap_ns"])')
    python3 -B "$SKY/clock_frames.py" group-turns/sample.mp4 --click-ns "$TAP_NS" --out group-turns/frames.json
    python3 -B "$SKY/turn_pixels.py" group-turns

turn_timeline.py 区分原生可用控件、布局回执和模型请求耗时。turn_pixels.py 用 ffprobe、ffmpeg、Pillow 和 NumPy 对照原始录屏和每轮截图。完全可见的文本和按钮全部匹配才计为可见内容齐全。相邻屏无法区分、画面被裁切或匹配不稳时，检查报告和原片，不用布局时间代替录屏时间。

### 按钮反馈和连续拖动

Next 的点击范围可以大于可见按钮。独立按钮直接由 Next 包住。需要整行响应时，给实际动作的 Text 标上 nativeID="action-caption"。宿主优先取标记文字的实测中心，单一标签或唯一紧凑的行尾操作也能自动定位。按钮正文原地透明，旋转指示器绝对定位，不改变布局。只有命中的实例进入 busy，同一工具拦截重复提交。无明确动作标签的复合区域只能显示角标。开启动效减弱时用静态标记。

首个选择点亮原生入口。后续操作由 RN 记录请求归属和等待状态。在支持 turnSignal 的快通道上，每次首段模型内容发出一次独立通知，进度线从等待进入输出阶段。新页面可用前保留原按钮，完成时收尾，失败清除。它是阶段提示，不反映实际 token 百分比。tree 的 loading、button.face、原生 touch.up 和 draw 可交叉核对。当前进度通知为三个大端 int32，依次是 -1、slot、turn，不携带源码，也不产生新的渲染版本。

有连续参数时用 Scrub 包裹模型自绘的拖动区域，宿主只传递横向 0 至 1 的位置，图形、映射、即时运算和解释由当前组件负责。lesson_turns.py 在已装 org.haipro.liveos.fiveqa 合成笔记的同一 QA 环境中测一轮生成与四次本地拖动。用 --guide 指定 float-js/turn-learn.md，--request 传入实验需要，--prefix 指向同一 RN 包，--flash-port 指定个人回环网关，由标准输入读入对应凭据。测量时区分首次生成及一次可选修复与随后触点驱动的变化。运行后恢复浮窗权限与触点显示，检查 Skydive 已停。

### Codex 循环生成教学卡

在上面的单个测试模拟器和合成笔记环境运行。沿用 float-host、org.haipro.liveos.fiveqa 和个人 Codex CLI。首次运行与多次复测都先启动空白浮层、编译器、临时 Codex 会话和本地传输。手机收到试一试的原生 selection 后才发题目。需要 Codex app-server 提供隔离动态工具支持。只有 publish 可以提交当前 MDX。首轮和后续修订均通过编译与原生绘制检查，首轮的滑杆和绘图区域实测位置、参数、坐标回送至同一次 Codex 运行。上限五次工具调用，包括错误修复。后续更新保持相同挂载身份和首行状态声明。

Plot 是按函数采样的通用几何画布，标记点用真实 fn 求值。Scrub 支持裸数值范围控件和原有自绘子节点两种使用方式，滑动无需发模型请求。实验明确提示首版先给函数图和可拖动参数，第二版补充讲解，不提供题目答案或第一屏源码。脚本不需要 Skydive 语音服务，退出时清理模拟器测试进程及权限。

该教学实验默认通过 Codex app-server 的 Responses 接口调用 DeepSeek V4.1 Flash，使用非思考模式。个人回环网关暴露的模型名为 deepseek/deepseek-flash，响应别名为 deepseek-flash。仅为本次子进程声明 provider，不改桌面配置。禁止模型降级和改道。请求参数、线程结果及发布时间存在 log.json。上游内部版本以 DeepSeek 官方模型对应表为准。

短时响应实验使用 --flash-direct。脚本预先连接官方 api.deepseek.com，TLS 会话由本机仅监听回环的进程内适配器持有，入口使用一次性随机授权。它只转发当前教学线程的 Responses 流，转成官方模型别名，工具仍由 Codex 执行。在 log.json 的 responses 中记录连接准备、请求发出、响应头、首段工具参数与结束时刻，不记录密钥或请求正文。请求只在点击后发出。HTTP 响应头到达时可能还没有工具参数，计时不要用它冒充首段代码。工具回调与流的末尾可能重叠，按实际时间轴去重。

直连模式需要个人官方接口凭据。原网关模式使用 --flash-port 13445 和对应的网关凭据，二者互斥。两种模式均由启动方将当前通道的凭据通过管道送入标准输入，下例假设已把官方凭据输入管道放在文件描述符 3。不要将凭据写入命令行或文件。需要复现过去的个人订阅基线时，改用 --provider openai --model gpt-6.2-sol --tier ultrafast 并去掉输入重定向，该配置不读取 DeepSeek 的凭据。

    ROOT="$HOME/haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/float-qa/curve-loop"
    node "$SKY/float-js/build.cjs" "$ROOT"
    "$SKY/run_codex_lesson.sh" fresh-run --provider deepseek --flash-direct <&3
    RUN="$ROOT/fresh-run"
    TAP=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["tap_ns"])' "$RUN/log.json")
    python3 -B "$SKY/clock_frames.py" "$RUN/sample.mp4" --click-ns "$TAP" --out "$RUN/frames.json"
    python3 -B "$SKY/verify_codex_lesson.py" "$RUN"

回放使用原始设备单调时钟，stages 中每次 device_ns 减 tap_ns 得到该版滑杆和曲线均可用的时间。verify 脚本使用 FFmpeg、NumPy、Pillow 对比抛物线两侧弧线，first_drag.selection_ms 是按下入口到用户实拖见效的时间。不要把滑杆单独挂载的回执、网络完成时间或平稳终帧误当作上述指标。最后一轮回执之后仍可继续演示拖动。独立复测要使用新目录，保留失败样本。

### K 线与做空的模拟教学

沿用上面的预热直连及录屏，启动时选择 short。short_lesson.py 提供合成题目、历史 OHLC 和结果校验，未提供任何页面代码。第一轮、第二轮的模型返回与渲染版本均单独保留。在 float-js 修改运行时后要先重建 prefix.js。

    node "$SKY/float-js/build.cjs" "$ROOT"
    "$SKY/run_codex_lesson.sh" short-trial --lesson short --provider deepseek --flash-direct <&3

Candles 只把传入的每项 [开、高、低、收] 映射为实体与影线。可选 price 提供本次模拟收盘价，以上根收盘价开盘，追加一根实时蜡烛。同价时仍应出现一根横线。模型负责传入数据、选择颜色、范围与位置，并自行计算盈亏。允许扩大域以容纳新价格。不同版本可能改变滑杆的父节点，短线教学卡若正在拖动，则在抬手回执之后再提交下一版。首轮不等待。遇到明显错误的静态乘法等式时把错误交回同一个会话修正。

计时从设备 selection 开始。首拖见效须在原片验证价格和对应盈亏的数字变化，排除触点和单独的 K 线变化。同步核对 tree 中 slider.value.text、candles.value.text 及盈亏文字。以 100 元卖空 10 股为例，回补价格 95／100／105 元时毛盈亏分别为 +50／0／−50 元，不涉及交易或费用。首版可交互、第二轮发布和内容正确分别核对。不要用抛物线专用的像素验证器评估价格变化。

#### 点按后再生成下一屏

    "$SKY/run_codex_lesson.sh" short-path --lesson short --followups 4 --provider deepseek --flash-direct <&3

首屏和四次追问共五屏，沿用同一条临时 Codex 会话。可选 --manual 由操作者在录屏期间自行点击与拖动，测试窗口 85 秒。自动模式从当屏实际可见的按钮里优先点未访问过的选项，按从上到下、从左到右排序。拖动用例依次试算 95、105 和 100 元。所有 Next 的意图和页面内容在点击后由模型逐轮决定，未点的分支没有页面。拖动在本地计算，不触发生成。

首屏从原生 selection 计时，后续从命中上个按钮的 touch UP 计时，终点是新版本可操作的 Android 画面回执。逐轮核实 turn-NN/input.txt 的当前价格、screen.mdx、原生价格与盈亏以及原片上的控件。log.json 的 turns 记录各轮请求、编译尝试和渲染时间，responses 的 audit_start 至 audit_end 为相应请求区间，含工具调用后的收尾消息。遇到重新生成时保留重试耗时。此流程复用测试入口，不启动语音监听。

#### 在追问时流式更新局部 MDX

    "$SKY/run_codex_lesson.sh" short-incremental --lesson short --followups 4 --flash-direct --incremental <&3

运行器按需构建 short-delta 的 Metro 前缀。此模式保持同一条 Codex 会话。flash_direct.py 从已确认的模型工具参数流中读取 source，把完整行交给单写入队列。delta_lesson.py 用行首名称定位区域，按当前区域单独进行 MDX 降级、类型检查、编译和 Android 热加载。已提交内容不会重复传输。若设备还在绘制，下一批可以合并尚未下发的变化。下一问按钮在最终提交时解锁。用户拖动绑定设备上的 ui.p，生成过程中仍能修改，初始值不会因后续提交被重置。ui.ohlc 只绑定本题固定的模拟历史价格。没有预生成下一页。

自动测试在第一屏出现滑杆后开始拖动，以后每个追问按下后也尝试拖动。五轮目标依次为 95、92、105、108 和 100 元。可加 --manual 手动操作。每轮目录 call-N.mdx 是本次模型提交，regions.json 是当前合并结果，screen.mdx 是为审阅拼出的整页源码。实际下发的区域名、字节数、时间和摘要在 turns[].renders。用对应的 draw、tree 和录屏帧核对。以新答案并有可操作滑杆为首个有效更新，已有滑杆、加载状态和单独的价格变化均不计入。另核对下一问按钮启用与实际画面。模型的 done_ns 和 Android 时间属于不同时钟，需要先用 turn_timeline.clock 换算。不可用工具调用后的收尾响应计算生成时间。

单张增量卡片直接采用 Android 分配的高度，标题以下由 RN 分配剩余空间。验收时用同一份已记录的 MDX 对照回放和实时生成分别检查。核对每次原生 draw 与 tree 对应，观察单行、多行说明切换、图表加入或移除以及拖动过程。正常字号下所有内容应在一屏内，追问按钮距底部约 20 dp，滑杆和按钮的 Y 坐标不随中间内容变化。极端字号或过长内容仍应允许滚动。回放不能用于报告模型生成耗时。

#### 跨场景卡片回归

    for task in garden coffee show; do
      "$SKY/run_codex_lesson.sh" "$task-01" --lesson "$task" --incremental --followups 4 --flash-direct <&3
    done

每次运行使用新的输出名，并从上面的文件描述符逐次读取一行个人接口凭据。三个场景共享 float-js/card-delta.md、区域编译器、原生控件和录屏流程。card_cases.py 只提供题目、输入域、自动拖动目标和独立验算，不提供画面代码、问题顺序或预生成结果。花园验算 40 米周长对应的矩形面积，咖啡验算 18 克每杯、粉水比 1 比 15 的注水量，赶演出验算固定 19:00 到场的最晚出门时间。

分别报告打开和追问。记录每次失败、重试和跨区域覆盖。原生布局树只证明可触摸和边界，还要在原片检查图形是否溢出、动态值和说明能否对应、下一问何时真正可见。单次卡片通过不能推出全场景稳定。

#### 在相同输入下观察一次操作改变了什么

    "$SKY/run_codex_lesson.sh" coffee-action-01 --lesson coffee --incremental --action-views --followups 3 --flash-direct <&3

也可用 garden 或 show。测试普通追问仍用上面的命令。操作视图模式使用 float-js/action-views.md。模型负责操作文案和工作区内容，三个区域分别保留输入、替换工作区、更新按钮。下一步收到真实点按后才发起生成。已有滑杆在流式更新时保持可用。结构检查会拒绝仅更改文字、配色、数字的提交。结构不同不等于视觉清晰，还要逐帧复核。

与边生成边拖动的测试区分开。自动脚本先保持输入值，待本次更新完成并记录 arrivalN.png，再拖动并记录 turnN.png。旧图用上轮拖动后的状态，本轮用刚更新后的状态，两者数值必须相同。比对原片中触摸前、下一次拖动前的两个稳定帧，检查实际操作是否完成、标注和数值是否对应、按钮与正文是否互相遮挡。入参由 card_cases.py 提供，方案尺寸、咖啡分段和出门时间均是示例。每次生成保留原始 MDX，不能用旧图重画替代实测。

### 单工具首帧与提前交互

验证首稿时，单独统计每版提示词的实际模型调用次数。出现修复、重试或手工修改时，不能计作一次生成通过。用同一意图与落点录制对照，逐帧核对入口在加载、补全、交互前后的屏幕坐标，并用两次切换核对应收金额和复原状态。参考实现只用于对照，不加入模型输入。

使用默认「点开时生成」，保持测试底页、运行时与设备匹配。aa_one.py 先用新的一轮 Skydive 语音和真实测试群聊截图决定单个入口，收到指令后立即关闭语音服务。计时以原生选择事件为零点，不含此前的识别和预热时间。复用相同意图复测时使用下列命令，仍会发出实际模型生成请求。

    "$P" -Bu "$SKY/aa_one.py" group-repeat --seed group-demo
    python3 -B "$SKY/clock_frames.py" float-qa/one-tool/group-repeat/sample.mp4 --result float-qa/one-tool/group-repeat/result.json --out frames.json
    python3 -B "$SKY/aa_measure.py" float-qa/one-tool/group-repeat

只复用工具用途、输入事实及锚点，预热空的 RN 宿主、编译器和 HTTPS 连接，只有真实点击才触发生成。首块使用最小状态和真实操作，后续纯计算函数和视图可以在同一 MDX 源流中追加，挂载过程保持操作状态。FastLane.arm 在测试包的私有目录创建一次性标记。打开本地转发后只接收 shell 或 root 提交的、带摘要并对应已点开工具的增量。增量预检不通过时不会装载。服务限制在隔离的测试模拟器，前台或内容变化则停止。退出后检查进程、临时授权、转发、触摸提示恢复情况。

录屏保留 screenrecord 原始时间轨，不能先转码。核对控件首次出现以及第一次操作后的内容变化，从零开始数帧，传入 aa_measure.py 的 --first 与 --response。首帧不计空外框、加载图和触摸提示。触摸完成时刻取对应按钮的 UP，交互成立另需核对已接收该动作的树和屏幕结果。主机的 last_content_ns 表示最后一段代码抵达，不是服务端生成时刻。取前后两组校时中各自最低 RTT 的中点，用双方偏差的平均值计算相对时间，另报往返误差与漂移。热机单次数据不能当作冷启动或稳定分位数。墨迹的独立测试见 ink/README.md。

### 独立工具与流式渲染

在模拟器应用列表打开「悬浮工具」选择下一组标注的生成方式。完整的 content query、update 命令和错误见 float-host/README.md。此偏好在 Android 收到 trigger 时读取一次，记录在 files/generation-mode。设置页不会启动语音、浮层或模型请求。

- 点开时生成（on_demand，默认）仅在 files/selections.json 收到该工具第一次原生点击后发起请求。加载中的重复点按和切回不会重新生成。RN 空外框可预热，预热不生成内容。
- 并行生成全部（parallel）在标记出现后为每个工具分别提交请求，未打开也会产生用量。在生成中点开会展示最新可用部分，已生成完成则直接显示完整工具。模型请求可以重叠，同一编译管道和屏幕提交队列按顺序写入。
- 每个工具只读取自己的请求和本次标注的初始屏幕信息，不读取兄弟工具的选择或计算结果。修改晚饭人数只修改晚饭面板，修改乘客只修改车费面板，合并账单依据原始聊天内容。没有工具间的状态订阅。单个工具生成失败不会阻止其余工具继续。

每个 SSE 增量抵达后，stream_prefix.py 找到可展示的边界。只为完整标签临时补闭合标签，不把半段表达式或未完成的函数交给设备。预览和终稿都走 MDX 编译、类型检查和可读性检查，终稿另外要求真实操作。只接受已展示前缀的后续扩展，不将改变了已挂载 hook 的修复稿强行拼入。增量装载保持槽位内的组件身份和操作状态。屏幕提交可能落后于网络流，不能把数据到达时间当作首帧时间。

通过以下回执核对独立性、增量显示与复用情况。模型输入与输出只用于本次隔离测试，诊断与原稿不发布到展示页。

    adb -s emulator-5588 exec-out run-as org.haipro.liveos.floatqa cat files/generation-mode
    adb -s emulator-5588 exec-out run-as org.haipro.liveos.floatqa cat files/selections.json
    adb -s emulator-5588 exec-out run-as org.haipro.liveos.floatqa cat files/tree.json

tree.json 的 slot 是正在显示的入口，revision 是提交序号，slots[i] 包含 samples、complete 和 failed。按 files/frame.json 的屏幕原点和 density 将控件中心换成物理像素后使用 adb shell input tap。每次切换后重新读按钮位置。report.json 中 widgets[i].calls 是模型调用记录，renders 是每次增量的接收与显示回执。只记录了 layout 不能证明生成时的交互，需要核对触摸及后续状态。
