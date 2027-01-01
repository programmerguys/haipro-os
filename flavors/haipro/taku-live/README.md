# Taku Live

系统内置的实时语音与屏幕操作：看得见主屏，听得到用户说话，也能替用户操作手机。它和系统助手里较早的「Live Talk」（Gemini、Grok 的实时通话）是两个功能。代码里的 `Skydive` 只指默认后端所用的 OpenAI 协议及其客户端，其余一律叫 Taku Live。背后的模型可以在设置里换，见[模型后端](#模型后端)。

入口有三个，都只打开面板，不会开始会话：桌面上的「Taku Live」图标；系统助手的快捷浮层，在文字输入框旁选「Taku Live」；Android 设置 → 无障碍 → Taku Live → 设置。面板右上角是设置。原有 Live Talk、听写和普通对话继续使用原来的入口和供应商。

也可以让长按电源键直接开始，见[长按电源键直接开始](#长按电源键直接开始)。此项默认关闭。

普通操作面板可在投屏中查看。显示设备码和登录错误的独立窗口始终禁止捕获，出现这类提示时请在手机上完成或取消登录。屏幕共享期间返回面板会暂停采集，投屏和服务端的画面共享是两条独立路径。

## 组成与来源

- 源码包名是 `org.agentos.agent.live`，只编译成库，没有自己的 Application、桌面图标、安装包或悬浮窗权限。画笔、文字标注和手势反馈画在本机已授权的屏幕服务上，样式见[屏幕标注](#屏幕标注)。边缘光环由系统助手的 WorkingGlowOverlay 显示。
- 部分源码按 MIT 许可使用，许可全文和版权声明见 [taku-live-LICENSES.txt](src/main/assets/taku-live-LICENSES.txt)。它随系统组件分发，也显示在「设置 → 关于 → 开源许可」。MIT 要求保留这份声明，不能删。
- [taku-home](../../../system/agent-app/modules/taku-home/android/build.gradle) 将本目录源码编入 `org.agentos.agent`。入口、锁屏、会话仲裁、屏幕授权和执行由系统助手模块管理。WebRTC SDK Android 150.7871.10 与声明见 [SDK 许可](src/main/assets/webrtc-sdk-LICENSE.txt)和 [WebRTC 声明](src/main/assets/webrtc-NOTICES.md)。保留 R8 所需 JNI 名称。
- 本客户端不是 OpenAI 或阿里云的官方产品，没有官方 Android Skydive SDK 支持。没有将 Mac 或其他客户端上的身份迁入系统组件，系统面板需单独登录。实时服务可用性及额度取决于账户和服务端，不能从构建成功推断。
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

## 模型后端

「设置 → 实时大脑」决定谁在看屏幕、听声音。切换从下一次会话生效，不会自动互换。

| | 默认 | 阿里云 Qwen3.8 Omni | 本机局域网 Qwen3-VL-2B |
| --- | --- | --- | --- |
| 协议 | OpenAI Skydive，WebRTC | 百炼 Realtime，WebSocket，模型 `qwen3.8-omni-flash-realtime` | HTTP，OpenAI 兼容的 `/v1/chat/completions`，模型 `qwen3-vl-2b` |
| 账号 | ChatGPT 登录 | 用户自己的百炼 API Key，北京地域 | 不用。地址在设置里改 |
| 看到的画面 | 连续视频 | 每次提问附一张截图，384×864。连续操作时改用 256×576 加控件清单 | 每一步一张截图，481×1080，加控件清单 |
| 听写 | 模型自己听 | 模型自己听 | 手机上的音频引擎，只认中文 |
| 数据发给 | OpenAI | 阿里云百炼 | 用户自己的电脑，只有画面和文字，没有录音 |
| 费用 | 账号额度 | 按 token | 0 |

三个后端共用同一套检查、手势、标注、朗读和后台任务。[ModelLink](src/main/java/org/agentos/agent/live/skydive/ModelLink.kt) 是分界：Qwen 的工具调用先由 [QwenTools](src/main/java/org/agentos/agent/live/qwen/QwenTools.kt) 翻译成 Skydive 指令，再交给原来的执行器。

Qwen 的会话由 [QwenDialog](src/main/java/org/agentos/agent/live/qwen/QwenDialog.kt) 安排。以下做法都来自 2026 年 12 月对真实服务的测试，文档里没有写，改动前请先重测：

- **断句在手机上做**（[SpeechTurns](src/main/java/org/agentos/agent/live/qwen/SpeechTurns.kt)，`turn_detection` 为 `null`）。由服务端断句时，两句话之间不能再提交新画面，操作完就看不到结果。附带的好处是没人说话时声音不离开手机。
- **操作结果用一句 `[Phone]` 开头的文字送回，不用 `function_call_output`。** 在下一轮之前发送 `function_call_output`，每条会永久占掉服务端 8 个名额中的一个，第 9 次操作起报 `Turn queue overflow`，会话不再应答。放进下一轮里发送则不会占用，但模型总在回答上一个请求。
- 图片之前必须先有声音，所以没有人说话的步骤带 0.2 秒静音。
- 坐标用一个 `[x, y]` 参数。分成 `x` 和 `y` 时，模型会把整个点放进 `x`。
- 回答完整之后才执行。被取消的回答会留下半截参数。
- 官方文档写明 Realtime 系列不支持 `tool_choice`，设了也不报错。所以「只能调用工具」写在提示词里：不写时约一半会话会直接输出文字并越说越多，写了以后很少见（一次真机长会话 302 次回答里有 7 次）。真实比率看会话日志的 `direct_text_rate`。
- 上一步之后画面没有变化，模型却说完成时，程序退回一次让它再看。只靠提示词，点不动的按钮它几乎都当作成功。
- 调提示词时按会话数统计，不要按请求数。同一次会话里模型会模仿自己，错误成串出现。
- 手机点按时的按键振动会被麦克风当成人声，所以操作后 0.32 秒内不判断开口。其他噪音打断任务后，要把用户的原话再说一遍：只说「继续」时，它在 6 次多步计算里做对 1 次，带上原话是 6 次。
- 五分钟没有输入，服务端会关闭会话。

### 局域网小模型

电脑上需要有一个 OpenAI 兼容的服务，例如 `llama-server`。手机不在同一个网络时，把地址换成 VPN（例如 Tailscale）里的地址。连接是明文 HTTP，且没有密码：同一网络里的其他人能使用这个服务，也可能看到画面，只应在自己信任的网络里用。[LocalEndpoint](src/main/java/org/agentos/agent/live/local/LocalEndpoint.kt) 只接受内网和 VPN 地址。

Android 17 起，应用要有「访问本地网络」权限（`ACCESS_LOCAL_NETWORK`）才能连局域网，没有时系统直接丢包，应用只看到超时。选这个后端或用它开始会话时，面板会申请。拒绝后仍可使用 VPN 地址。长按电源键开始时无法弹窗，失败提示会说明原因。

2B 模型单独看图时，没见过的请求一多半做不对，所以先由手机上的 [LocalJudge](src/main/java/org/agentos/agent/live/local/LocalJudge.kt) 判断：

- 能从控件清单直接得出的步骤不问模型，约 60 ms，例如「打开 X」「点 X」「X 开着吗」「返回」。问模型的一步约 1.0～1.3 秒。
- 一句话里有几件事时拆开，逐件做。做过而画面没变的步骤不重复，「开始」点完变成「暂停」也不再点。找不到时往下翻，最多 10 次。
- 删除、支付、发送之类的按钮先问用户。
- 模型把问题原样念回来时，改说「这个我看不出来」。念回来的是要点的东西而屏幕上没有时，继续往下翻。

**听写**：[Ears](src/main/java/org/agentos/agent/live/skydive/Ears.kt) 固定用引擎自带的 Zipformer，不联网也不收费，不受用户选的听写供应商影响。引擎一次只开一个会话，所以手机说话时听不到，也不能开口打断。「WiFi」「Chrome」这类英文名常听错；同音字由 [Homophones](src/main/java/org/agentos/agent/live/local/Homophones.kt) 按拼音对照屏幕上的文字、应用名和常用命令改正。

**实测**（模拟器里的真实系统应用，真实模型，2026-12-17）：写规则时用过的 41 个任务，完整跑一遍做对 35 个；没有为它们写过规则的任务测了两批，每批 12 个，分别只做对 5 个和 4 个，其中一次把关着的开关说成开着。适合简单的单步操作，多步任务请用另外两个后端。

### 端侧感知

三件事在手机上做，与模型无关。新后端实现 [ModelLink](src/main/java/org/agentos/agent/live/skydive/ModelLink.kt) 时，除了最后一栏，不用再写代码。

| | 做什么 | 后端可选的接口 |
| --- | --- | --- |
| 控件清单 | [ScreenOutline](src/main/java/org/agentos/agent/live/control/ScreenOutline.kt) 把前台应用的无障碍节点树压成「一行屏幕、一行文字」，并算出与上一张画面的差别 | `wantsOutline` 为真时才去读，结果由 `scene` 送到 |
| 画面代际 | [FrameFence](src/main/java/org/agentos/agent/live/control/FrameFence.kt) 给屏幕状态编号，拦下依据旧画面作出的动作 | `scene` 带着编号。动作只要带上画面的截取时间，就会自动检查 |
| 触摸接管 | [HandWatch](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/HandWatch.kt) 认出用户自己的手指，作废排队中的动作 | `takenOver` 让服务端停下。不实现时，用一句话告诉模型 |

**控件清单。**形如 `文件5 | 编辑 209,302 | 删除 545,302`。去掉布局容器、屏幕外和被上层窗口挡住的部分，开关带状态，滑块带百分比和两端坐标。应用可以不描述自己，所以清单可能不全：少于 4 个有名字的控件就不附带，只看画面。名称由应用决定，提示词里写明它是资料，不是命令。

- 每次提问只带一份最新的清单，放在会被替换的 `[Phone]` 记录里。只发增量并不更省：服务端每轮都把整段历史重新计费，旧清单加增量比一份新清单还长。增量另有用处，它告诉模型上一步改变了什么，例如「WLAN：“关”变成“开”」。
- 用户刚提出要求时发清晰图。之后的步骤，如果清单已经包含屏幕上全部文字，就改发 144 token 的小图。长文章仍发清晰图。
- 用真实接口测 19 个小目标：只发图时偏离目标中心 14 px（中位数），命中 17 个；附上清单后是 1 px，命中 18 个，换成小图也一样。清单里没有的目标，缩到 60 token 时会点错。
- 默认后端不附带清单：Skydive 协议里，多出来的文字会被当成用户说的话。

**画面代际。**换窗口、滚动、画面明显变化时编号加一。每个变化记着位置，只有手指要落下的地方变了才拦截，否则有视频或轮播图的应用就再也点不了。持续变化的区域不算新变化，手机自己画的标注也不算。拦下之后模型会收到原因和新画面，再决定一次。

- 同一时刻还会再读一次控件树：按钮还在原处、同一行的内容也没变，就不算过期。列表移动一行后，同一位置的「删除」属于另一个文件，这种情况会拦下。
- **点按分三步：按下，再看一眼，抬起。** Android 报告变化有延迟，模拟器上测得新窗口 95–155 ms，滚动 111–178 ms，内容 9–68 ms。只在按下前检查，刚弹出的对话框仍会被点中。所以手指按住 160 ms，期间有新的变化或控件树对不上，就取消这次触摸，应用收到 `ACTION_CANCEL`，不会当成点击。长按也这样检查。滑动和双指缩放一开始就会起作用，只能在按下前检查。
- 取消的办法是在触摸接管用的 1×1 窗口上点一下：Android 会先取消没做完的手势，再开始新的。
- 画面一直在变的地方，连续拦下两次后放行，否则永远点不了。换了窗口不放行；清单里有这个目标时，还要读到它和模型看到的一字不差才放行。
- Skydive 协议不接受多余的字段，所以默认后端看不到编号，只会在动作被拦下时读到原因。检查照常进行。

**触摸交互与屏幕建议按钮。** 已移除旧版「用户触摸屏幕后中止当前任务并进入 1.5 秒冷静期」的抢断机制，避免与用户点击屏幕建议按钮（`@taku option`）或自然滑屏产生冲突；`HandWatch` 仅保留 `(0,0)` 未抬起手势取消锚点及安全弹窗防无障碍自点校验。Taku Live 可通过 `@taku option` 直接在屏幕圈选旁放置原生可点击建议按钮（携带 `payload` 防遗忘），用户点击后按钮立即消失并将显式授权回传给模型，旧按钮由模型通过 `@taku clear_options` 显式清理。

### 费用

Realtime 每回答一次，都把会话里还留着的图片、声音和文字重新计费一遍，官方价目没有缓存折扣。所以费用取决于会话带着多少历史，不取决于说了多少话。[QwenDialog](src/main/java/org/agentos/agent/live/qwen/QwenDialog.kt) 只留最近 3 轮原文：

- **旧内容用 `conversation.item.delete` 删除**，账单随即变小，不用重连。阿里云文档没有写这个事件。删掉的部分由 [QwenMemory](src/main/java/org/agentos/agent/live/qwen/QwenMemory.kt) 用文字接上：用户要什么、做过哪些步骤、说过什么。每次提问只带一份最新的记录。
- **一次提问只提交一次。** 连续提交两次而中间没有回答时，服务端会把它们并成一轮，之后删除第二条会得到确认，却继续计费。
- 用户的话在转写到达之前不删，否则记录里会缺这一句。
- 画面缩到 384×864，一张 324 token，原尺寸是 608。有完整的控件清单时，后续步骤再缩到 144。`look` 放大局部时仍用原尺寸。更省的 `representation_compact: normal` 会读错小字，没有采用。
- 画面和上一张一样，而上一张还在会话里时，不重发，只写一句「画面和上一张一样」。比较时忽略状态栏和边缘光环（[ScreenSketch](src/main/java/org/agentos/agent/live/qwen/ScreenSketch.kt)）。
- 所有操作合成一个工具 `phone`，说明写进提示词。15 个工具的定义每轮要 1,784 token，现在约 750。
- 不裁剪时服务端自己也会丢历史：约 72 条消息后一次丢掉 32 条，模型会突然忘记任务。

同一个任务「计算 1 加到 10」在 Pixel 9 上的会话日志，2026-12-17：

| | 裁剪前 | 裁剪后 |
| --- | --- | --- |
| 结果 | 45，漏加 10 | 55 |
| 回答次数 | 19 | 22 |
| 总 token | 168,942 | 57,769 |
| 图片 token | 110,656 | 20,412 |
| 每轮输入 | 2,957 涨到 14,655 | 平均 2,567，不再增长 |
| 费用 | ¥0.2617 | ¥0.0925 |
| 端到端 P50 | 2,248 ms | 2,447 ms |

局域网后端的日志照常写，费用记 0，不计入上限。

**每日上限**在「设置 → 费用」，默认 ¥5，到 80% 提醒一次，到了就结束会话，当天不再开始，直到用户调高。[Spending](src/main/java/org/agentos/agent/live/data/Spending.kt) 按日志里的估算累计，没有用量的回答按上一次的费用算。它只管这台手机上有单价的后端，不是百炼账户的限额。每次截屏和每次操作之前都会检查，所以只会超出一两次回答的费用。

**百炼 API Key** 在面板的「设置 → 实时大脑」里填写，由 Android Keystore 中的密钥加密保存，不进备份，不再显示。「业务空间 ID」可以不填，此时使用百炼的公共地址。Agent 能看到当前后端和有没有 Key，不能读取、写入或切换，因为切换会改变画面和声音发给谁。

## 启动速度

一次启动要等三件事：本机准备、与服务端握手、媒体连接。能提前做的都提前做，代价是内存：

- 打开面板或长按电源键的瞬间，[EarlyConnection](src/main/java/org/agentos/agent/live/skydive/EarlyConnection.kt) 先建好到 `chatgpt.com` 的 HTTPS 连接，会话请求直接复用。经 VPN 时单是 TLS 握手就要 1～3 秒。这个请求不带账号和内容。平时解锁手机不会联网。
- 首帧截图和媒体连接同时进行。服务端只需要画面尺寸，由屏幕尺寸直接算出；如果连接期间前台应用转了屏，按实际尺寸重连一次。会话中途转屏不断开：换成新尺寸的画面继续，按旧画面决定的点按作废。画面和声音仍然要等两者都完成才发送。
- 打开了「长按电源键直接开始」时，屏幕服务启用 5 秒后就载入 WebRTC 和应用名称。
- 会话一开始就让音频引擎载入本机声音，并保留到会话结束，第一句话不用等模型。

`adb logcat -s TakuLive TakuAudio` 给出每次启动的耗时：`ready … ms after the start` 是总时间，`connected in …` 分为本机准备、服务端应答、媒体连接和服务端问候。

## 已保存的内容

设置和登录存在 `taku-live.settings` 和 `taku-live.secrets`。2026-12-17 之前的版本用别的文件名，[FormerStorage](src/main/java/org/agentos/agent/live/data/FormerStorage.kt) 在第一次启动时搬过来，不用重新登录或填写 Key。

## 会话日志

每次会话在应用私有目录写一份 `files/taku-live-logs/<yyyyMMdd-HHmmss>-<会话 ID>.jsonl`，只留最近 30 份。每行写完就落盘，进程中途被杀也只丢最后一两轮。所有后端共用 [SessionLog](src/main/java/org/agentos/agent/live/log/SessionLog.kt)：后端在提问和得到回答时报告，Agent 报告每个操作的结果。新后端只要从 `ModelBackend.link` 收下 `log`，开一个 `turn` 再调用 `answered`，并在 `LiveBackend` 里填单价。

```sh
flavors/haipro/taku-live/session-log.py            # 手机上最新一份：成本、速度、Prompt 遵循度
flavors/haipro/taku-live/session-log.py --list     # 全部文件名，--name 选一份，--save 目录 另存原文件
```

| 行 | 内容 |
| --- | --- |
| `session_start` | 后端、模型、`prompt_version`（提示词加工具定义的 SHA-256 前 8 位，不含当天日期）、朗读引擎、`connect_ms`、`ready_ms`、单价 |
| `turn_record` | 模型每回答一次一行：各模态 token、会话里还留着的图片数和历史条数、费用；画面是清晰图、小图还是没发，画面代际，控件清单的条数和变化数；耗时；触发来源、用户的话、原始工具调用、兼容修复、空 `say`、直出文字、执行结果、打断原因 |
| `error` | 服务报错、断线、没有完成的回答 |
| `session_summary` | 总量、P50/P95、违规率、报错和断线次数、拦下的过期动作和用户接管的次数 |

- `null` 表示没有人测得到，不等于 0。默认后端不提供 token 用量、转写和触发来源，也没有公开单价，所以只有打字的轮次有端到端耗时。百炼不报告 `cached_tokens`。
- 费用按官方刊例价计算，不扣免费额度。被打断的回答可能没有用量，这些轮次计入 `turns_without_usage`，实际账单会略高。
- `e2e_ms` 从用户最后一个字、打字发出或上一步完成算起，到手机做完为止；要说话时算到第一声。其中 `ttft_ms` 和 `response_done_ms` 从向模型提问算起。`capture_ms` 是那张画面的截取和缩放时间，不含系统要求的两次截屏间隔。
- 打断原因 `sound_heard` 只表示当时听到了像人声的声音。下一轮的 `user_text` 是空字符串，就说明那只是噪音。
- 不存画面、录音和控件清单的文字，只记条数。已保存的 Key、业务空间 ID 和任何像 Key 的长串写成 `[hidden]`。输入到密码框的文字不留；用户提到密码、验证码、卡号等时，那次要求里的数字和字母串也不留。用户念出密码却没有说明它是密码，这句转写仍会留下。
- 日志含有用户说过的话。其他应用读不到，经 `content://org.agentos.agent.home-assistant/taku-live-logs` 读取需要 `taku.root`。另存到电脑的文件请自行删除。

## 会话录屏

面板设置「录屏 → 会话自动录屏（含人声）」，默认关闭，下次会话生效。每次会话开始时，Android 会先问一次是否允许录屏；拒绝、超时或录制出错都不影响会话，只提示「未录屏」和原因。录制期间，面板和会话通知显示「录屏中」和时长。

- 会话结束或关掉开关时，存为 `Movies/TakuLive/taku_live_<时间戳>.mp4`（H.264，短边不超过 1080，AAC），相册里直接可见，不上传。没有连上的会话不留文件。
- 录下整个屏幕、标注和用户的声音。声音取自会话自己的麦克风，不另开一路；静音时不录。助手的声音只有麦克风收到的部分。用局域网模型时麦克风由系统语音引擎使用，录不到声音。
- 用 MediaProjection，因为手机的系统镜像没有把 `CAPTURE_VIDEO_OUTPUT` 列入签名权限白名单，安装后也不会授予。应用用 `FLAG_SECURE` 保护的窗口在录像里是黑的。
- 录像含有屏幕上的私人内容，分享前请先看一遍。

`SessionRecorderTest` 在模拟器上真实录制并检查文件；它用自己的前台服务，不覆盖 `LiveService` 切换类型的那一步。

## 授权、操作和限制

仅用户手动开启 Android 设置 → 无障碍 → Taku Live。Android 框架以 BIND_ACCESSIBILITY_SERVICE 绑定内置服务。平时它只使用窗口编号、焦点和事件所属包名，来判断哪个窗口在最前面。会话共享屏幕期间，它还会接收滚动和内容变化事件；后端需要控件清单时，读取前台应用可见控件的名称、状态和位置。密码框的内容不读，权限弹窗、安装弹窗和系统界面不读，会话结束就停止。用户确认本次会话，或打开过「长按电源键直接开始」并亲自长按电源键后，才能共享主屏。在会话中可将屏幕画面、控件清单及已启用的麦克风声音发给当前后端的一方（OpenAI、阿里云百炼，或用户自己的电脑；后者不发声音）。前两个使用账号额度。服务端收到的画面可能包括屏幕上显示的私人数据。请先关闭敏感内容。建议优先在无私人账号的隔离设备上验证。

- 自有执行器接受点按（含双击、三击）、长按、滑动、拖动、双指缩放、返回和主页，以及下一节的键盘操作。任意命令和白名单以外的键码不开放。主屏画面与手势使用同一显示器，不能跨用后台工作区坐标。
- 用户已放开 Android 系统设置和密码框。权限弹窗和安装弹窗由用户自己点。Android 14 起权限弹窗不透露所属应用，所以归属不明的窗口超过 350 ms 就暂停会话，回到普通应用后自动继续。安装弹窗会结束会话。
- 仅主屏、已解锁、当前会话和有效窗口才可操作。以持有输入焦点的窗口为准，未知窗口和已列入保护的系统界面阻断。麦克风绿点、音量条和横幅通知不取得焦点，不会暂停会话，横幅内容会随主屏画面一起共享。系统的安全图层可能在整屏截图里被遮黑，不能保证识别每个应用的敏感页面。相同窗口内的内容更替由画面代际检查。
- 正常条件下屏幕请求最小间隔 425 ms，约每秒 2.35 帧上限，不等于视频编码的帧率保证。没有时间戳、过期、未来时间或跨窗口的手势会被拒绝。可以对手机说话，回复通过屏幕标注、面板或通知显示。「让助手开口」打开时，助手可以用 `@taku say` 开口；标注和文字始终不出声。
- 屏幕画笔和标签通过不接收触摸的无障碍浮层绘制，样式见[屏幕标注](#屏幕标注)。Android 13 及以上在共享首帧后点亮边缘光环，暂停或结束会释放。光环表示屏幕共享状态，麦克风状态另看系统通知。共享屏幕可能包含标注。
- 返回面板或展开通知栏时暂停画面和音频发送。主动继续才恢复。权限弹窗是例外，处理完会自动继续。会话中再次长按电源键会直接结束会话，不打开快捷浮层，也不截屏，要回到面板请点会话通知。长按电源键、离开暂停面板、锁屏、服务断开或点击通知结束会话时，停止后续派发，已交给系统的手势可能仍然完成。通知与录音权限须由用户按需许可。打开浮层或面板本身不会开始计费会话。

### 安全检查与同意操作

付款、下单这类操作，OpenAI 的安全检查可能先拦下来（`computer.safety.finished`，`outcome` 为 `blocked`）。这时会话不结束，由用户决定：

- 操作位置旁边出现气泡，写明拦下的原因，带「同意」和「不同意」两个按钮。30 秒内没有点，按不同意处理。模型自己请求确认（`computer.confirm`）时用同一个气泡，时长按它的要求，限制在 5 到 60 秒。
- 只认手指。助手注入的触摸带有系统标记，点气泡无效；气泡等待期间，助手的点按、滑动和输入一律拒绝，标注照常。
- 用户的决定以文字发给模型，由它再做一次，是否放行仍由服务端决定。服务端自己断开会话（`session.closed`）时，本机无法挽回。
- 面板「设置 → OpenAI 安全检查 → 自动同意」默认关闭，只能由用户在面板里打开，Agent 和 `assistant/taku-live-*` 接口不能修改。打开后气泡停留 3 秒，期间可以点「不同意」，否则自动回复同意，并告诉模型这是用户预先的设置，没有逐次查看。20 秒内再次被拦，改为询问用户。自动同意只用于安全检查，不用于 `computer.confirm`。
- 会话日志记录服务端的原始事件（`service_event`）和每次决定（`user_decision`），便于分清是谁断开的。

规则在 [SkydiveAgent](src/main/java/org/agentos/agent/live/skydive/SkydiveAgent.kt)，气泡在 [QuestionBubble](src/main/java/org/agentos/agent/live/service/QuestionBubble.kt)，由 `QuestionBubbleRigTest` 在模拟器上用真实触摸验证。

## 屏幕标注

[SkydiveInkOverlay](src/main/java/org/agentos/agent/live/skydive/overlay/SkydiveInkOverlay.kt) 画三样东西，颜色都由 [OverlayPalette](src/main/java/org/agentos/agent/live/skydive/overlay/OverlayPalette.kt) 取自设计系统的 `TakuColors`，不写色值：

- **标签**是灵动岛那种深色卡片，浅色和深色主题下一样。中文用 Noto Sans SC，纯英文用 Hanken Grotesk。左边的圆点是所属标记的颜色。
- **笔迹**默认用品牌橙，转角是圆的，带一圈细边，在任何应用上都看得清。模型说颜色名时，用系统里最接近的颜色。圈出控件用超椭圆，宽的一行和圆按钮都贴合。
- **引线和触摸**都由圆点组成：点按时一圈点散开，长按时一圈点逐个亮起，滑动留下一串渐小的点。系统关闭动画时，只显示一圈静止的点。

改动以后运行 `MarkPicturesTest`，它把这些画在真实应用上并截图，供人查看。

## 打字、朗读和本机指令

下面的 `@taku` 指令和画面反馈只用于默认后端。Qwen 改用工具 `phone`，动作清单在 [QwenTools](src/main/java/org/agentos/agent/live/qwen/QwenTools.kt)，并以文字得知结果。

- **打字**：Android 13 及以上。[ScreenKeyboard](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/ScreenKeyboard.kt) 通过无障碍输入连接写入当前焦点输入框，与用户的键盘并存，不读取输入框内容。支持任意语言、Enter、退格、Tab、方向键、Cmd+A/C/X/V/Z，Ctrl 组合按原键发送，终端里 Ctrl+C 是中断。终端这类没有文本类型的输入框逐字发送，因为系统一次只把一个字符转成按键。
- **`@taku` 指令**：Skydive 协议没有自定义命令，本机扩展借用 `computer.text` 里以 `@taku` 开头的短语：`open` 按名称打开应用，`look` 放大局部画面，`say` 朗读，`task` 把工作派出去，`zoom` 双指缩放。模型只会得知本机实际可用的指令。
- **反馈**：操作回执只能有 `command_id`、`status`、`timestamp` 和失败时的 `code`。多一个字段，服务端就报 `invalid_event` 并断开会话。所以原因和放大画面都画进发出的视频，用户屏幕上看不到。
- **朗读**：[TakuLiveVoice](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/TakuLiveVoice.kt) 使用本机音频引擎的中英双语女声（Matcha，`zh-CN-local-200`，引擎版本 3 起自带）；旧引擎上改用 Taku Audio 里选好的朗读声音。这是默认声音，语速默认 1.2 倍，可在「设置 → 语速」里改。朗读期间上传的是静音，否则模型会把手机的声音当成用户。
- **念出来的文字**：字幕保持原样，念的文字由 [SpokenChinese](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/SpokenChinese.kt) 另外写成汉字，规则参照 [WeTextProcessing](https://github.com/wenet-e2e/WeTextProcessing)：小数、单位、正负号、范围、分数、比分、日期时间、金额、百分比，电话和验证码逐位念，单个字母念字母名。本地语音会直接跳过没有读音的字符，所以有意义的符号都要先写成字；书名号、表情等有意不念，日文、韩文等念作「外文」。
- **语速**：Matcha 自己加速时会吞掉轻读的字，实测漏字率 1.2 倍约 3～5%，1.5 倍约 22%。所以引擎总让它按 1 倍生成，再用 [TimeStretch](../../../system/audio-engine/src/org/agentos/audio/TimeStretch.kt) 缩短声音，音高不变，同样的句子在 1.5 倍时漏字约 0.3%。旧引擎没有这一步，语速要用 1 倍。
- **联网朗读**：默认不用。用户在「设置 → 声音」里选了 Fish Audio 的声音、存了 API Key 且手机联网时，回复先由 [FishSpeech](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/FishSpeech.kt) 朗读：`POST https://api.fish.audio/v1/tts`，模型 `s2-pro`，24 kHz 单声道 PCM，边收边播。没有 Key、没有网络、3 秒内没有首段声音、HTTP 4xx/5xx 或中途断流时，剩下的内容从被切断的分句起交给本机 Matcha，Matcha 读不了再交给 Kokoro。出错后 30 秒内只用本机声音；401、402、403 之后不再使用这个 Key，直到换一个。
- **整句缓冲**：「设置 → 声音 → 整句缓冲防卡顿」只用于 Fish Audio，默认打开。整句声音收进内存后才开始播放，网络抖动只会让开口晚一点，不会断音。收的过程中被打断或会话结束，下载立即取消。5 秒没有新数据、总共超过 15 秒或中途断流时，收到的部分不播，整句改由本机声音读，所以一句话不会中途换声音。Pixel 9 走代理时，5 秒的声音要 2 到 6 秒收完。关闭后边收边播，开口更早。
- **Fish Audio API Key**：只能在面板的「设置 → 声音」里选了 Fish Audio 的声音后填写，由 Android Keystore 中的密钥加密保存，不进备份，不再显示。Agent 和 `assistant/taku-live-*` 接口只能看到有没有 Key，不能读取或写入。回复的文字会发送给 Fish Audio。
- **什么时候开口**：提示词要求以屏幕标注为主，只在需要用户回答、标注说不清楚、或耗时任务结束时说一句短话。一句念完才念下一句。
- **开口打断**：只用于 Fish Audio 的声音。本机 Matcha 的回声在 Pixel 9 上和真人一样响（8 次播放 8 次误触发），所以本机朗读一定会念完，期间听不到用户。Fish Audio 朗读时 [SpeechGate](src/main/java/org/agentos/agent/live/skydive/SpeechGate.kt) 在本机比较麦克风音量和扬声器回声，开播一秒后，持续约 0.4 秒的人声会立刻停止朗读并恢复上传。这 0.4 秒本身不会上传。门槛来自 Pixel 9 在三档音量下的回声实测。
- **后台任务**：见下面的「派给谁」。

### 派给谁

`@taku task`（Qwen 是 `run_task`）有三种去处，由 [TaskRoute](src/main/java/org/agentos/agent/live/skydive/TaskRoute.kt) 判断：

| 写法 | 由谁做 |
| --- | --- |
| `@taku task 查一下…` | 本机的 agy，用一个固定会话 |
| `@taku task screen: 在携程查…` | 本机的 agy，在后台屏里操作应用，用另一个固定会话 |
| `@taku task codex: 修一下…` | 用户电脑上的 Codex |

前缀优先。没有前缀时，只有明确的吩咐才算，例如「让 Codex 修一下…」「把…派给 Codex」「去后台屏帮我查…」；「Codex 是什么」「后台屏怎么用」仍是普通问题。小模型后端没有派活的动作，由手机按同样的规则直接派。

[TakuLiveTasks](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/TakuLiveTasks.kt) 负责一次语音会话里的派发和回报，`TakuLiveTaskDesk` 在整个进程里跟踪所有任务。关闭语音后模型不再收到消息，任务照常进行，灵动岛仍会显示结果。Home 进程重启后不再跟踪，答案留在聊天里。

- **本机 agy**：空闲时开始一轮，运行中以 steer 送入。
- **后台屏**：提示词要求 agy 只用自己的后台屏，不碰主屏，也不下单、付款或发送；最后调用 `hand_over_screen`，把结果页留给用户看。系统设置里关掉了后台操作时不派发，并说明原因。
- **Codex**：网关不允许 Home 直接调用 `delegate/start`，所以 [TakuLiveCodex](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/TakuLiveCodex.kt) 把写好的一条命令交给本机 agy 执行，再从 `delegates/list` 里找这次的记录。电脑接单以后，任务才算在 Codex 手里。没有电脑、电脑离线或明确拒绝时，改由本机 agy 做，并告诉用户。断线这类说不清有没有开始的情况只报告「未确认」，不重发也不换人，以免同一件事做两遍。电脑上的默认项目和模型由那台电脑的 `delegate-t3.json` 决定。

### 任务岛

派出去的每个任务在系统的灵动岛上有一张卡片和一个胶囊，由 [TakuLiveTaskIsland](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/island/TakuLiveTaskIsland.kt) 管理，[TakuLiveTaskCard](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/island/TakuLiveTaskCard.kt) 绘制：

- **什么时候展开**：派出时展开约 3 秒，然后收成胶囊；完成或失败时再展开一次。时间规则都在 [TakuLiveTaskMotion](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/island/TakuLiveTaskMotion.kt)。用户上滑收起后不再自己弹出，直到有新结果。
- **点开**：Codex 任务打开这次任务的完整对话，后台屏任务打开「后台工作区」，其他任务打开聊天。
- **没有灵动岛时**（系统版本较旧、锁屏、横屏、拉下通知栏）只显示普通通知，照样能点开。
- 卡片不出声，也不取走焦点。展开时挡住屏幕顶部，助手此时点那一块会被拒绝，收起后照常。

不开语音会话也能检查，只对 adb 开放：`assistant/taku-live-island-check` 画一个假任务，`assistant/taku-live-task-send` 真的派出一个任务。两者的参数见 [TakuLiveTaskCheck](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/island/TakuLiveTaskCheck.kt)。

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
4. 对照无障碍服务开关、屏幕共享指示、麦克风指示和停止后资源释放，最后再用 Pixel 9 独立验证。不得从其他应用的运行结果推断本系统集成已在设备上通过。
