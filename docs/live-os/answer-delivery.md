# LiveOS · 让 Agent 在系统中回答问题

**架构复核与改造建议　2026-12-14**

参照本地 `main@b61e3f26` 和工作区内已有的 Feed、系统助手改动。核对了 `integration/live-next@4b0f1578` 与 `feat/liveos-agy-hour@d1c8d862`。后两者均未进入这个 main。本文给出设计、取舍与证伪方法，所有新增接口均为提案。实施前把获批的正式目标、门禁和验收口径放回[工程契约](../HOT_RELOAD_EXECUTION_CONTRACT.md)，不在这里维护第二份进度表。

## 1　先做一个今天答不好的问题

用户在[世界时钟](../../system/agent-app/src/liveapps/ClockApp.tsx#L17)里问，“下周北京、伦敦、旧金山找 45 分钟开会。尽量别让同一个人总熬夜。我拖动时间时，让我看到谁在让步。”

- 如果只问“伦敦现在几点”，已有表达就够了。即便答案只用两分钟，比较多个时区时，能拖的时间轴也可能比一段文字更有用。
- 在世界时钟提问，优先在原有钟表旁边提供可关闭的比较视图。在聊天里提问，先在当前对话给一个可用结果，必要时提供“在时钟打开”。不能只因手机装了时钟就自动切走用户。
- 模型发现现有时钟缺少可拖动的比较和自定义计算，才为这次问题写程序。程序拿到获准的时区与规则，在手机上本地响应拖动。后续说“上次已经让伦敦让步了”，只更新关联的约束，保留刚刚选中的时刻。
- 时区时刻由可信时间计算产生。缺参会人工作时间、日历权限、历史记录或准确的时区规则时，明示假设或追问，不把“时区上可行”说成“大家都空闲”。创建会议和发邀请另行确认。
- 用户关闭，释放临时资源。用户说“以后跨国开会都给我这个”，才进入保留能力的流程。说“把世界时钟默认就改成这样”才讨论长期改写已有系统入口。

这个问题用于讨论工程边界，禁止为它加专用卡片、路由词或预制算法。盲测由独立 QA 在冻结宿主后另出题。

## 2　架构的关键变化

**把一次回答从一条消息扩展成可以由多个系统入口共同呈现的结果。** 一份结果可以同时有可读摘要、交互程序和若干显示位置。操作在同一个业务对象上继续进行。用户只说需求，无须自己挑选“文字还是程序、放哪里、用哪种技术”。

四个相互独立的决策不能绑成一条规则。

| 决策 | Agent 负责 | 系统负责 |
|---|---|---|
| 在哪里 | 比较当前对象、聊天、已启用的系统入口，选择主位置和必要的替代位置 | 派发真实可用的候选与授权范围，确认此刻仍然可见、可投递、不会打断人 |
| 用什么表达 | 选择文字、已有能力，或生成新的算法、布局、交互和行为 | 检查运行环境、数据契约、可访问性、资源和故障边界 |
| 能影响什么 | 声明读取需求、局部模拟、希望执行的动作 | 负责授权与执行。展示、持久化、写业务数据、向外发送分别判断 |
| 存在多久 | 根据本次任务建议临时、随事项、长期保留 | 执行到期、收起、恢复、撤销和清理。长期偏好以用户决定为准 |

热重载是实现新行为的一种手段。直接重用已有工具、用数据更新已存在程序也都是成功的回答。把每次回答都变成改系统包，会让小问题承担发布成本，把用户的版本历史塞满一次性内容。

## 3　代码审计

### 3.1　目前主聊天和系统改码走两条路径

| 已有实现 | 现在实际提供什么 | 卡住的地方 |
|---|---|---|
| [TaskBroker.java](../../system/assistant/broker/org/agentos/lab/TaskBroker.java#L501)、[AgyAcpChat.java](../../system/assistant/broker/org/agentos/lab/AgyAcpChat.java#L91)、[PhoneNativeTools.java](../../system/assistant/broker/org/agentos/lab/PhoneNativeTools.java#L159) | 按会话路由运行时。agy 通过 ACP 和手机工具授权执行 | 现有工具有 Matter、主动事件等，当前主线没有挂上实验分支的回合级 `live_ui`。不能把每个会话都当作 agy |
| [HarnessContext.java](../../system/assistant/broker/org/agentos/lab/HarnessContext.java#L279)、[主回复契约生成器](../../system/agent-app/scripts/export-reply-contract.ts#L81)、[AgentChatScreen.tsx](../../system/agent-app/src/components/AgentChatScreen.tsx#L296) | 主回答走 `primary-markdown`；`@taku.reply/1` 可以进入结构化卡片或 Panel 协议。另有文件交付路径 | 缺少经系统确认的“答案已在某目标生效”的一等结果。只改 RN 页面或提示词，旧的主回答契约仍然存在 |
| [MatterBridge.kt](../../system/assistant/broker/org/agentos/lab/MatterBridge.kt#L19)、[GenUiSurface.tsx](../../system/agent-app/src/genui/GenUiSurface.tsx#L23) | 可复用来源、稳定实体、命令和原生局部更新 | `matter.present` 的手写展示仍经过 `UiCardRequest` 形状校验。GenUI 已知原语适合快路径，不能承担任意新程序的全部表达 |
| [HarnessEnvironment.java](../../system/assistant/broker/org/agentos/lab/HarnessEnvironment.java#L62)、[系统助手会话](../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/SystemAssistantSession.kt#L273) | 已传前台、显示器、可选截图、Fusion 目标等线索。屏幕内容被标为不可信输入 | 缺少对象与当前可写实例的证明。提问时看到哪个窗口，和生成结束后可以把答案挂到哪里，是两个问题 |
| [LiveOS 技能](../../system/assistant/assets/skills/haipro-live-os/SKILL.md#L73)、[开发技能](../../system/assistant/assets/skills/taku-app-development/SKILL.md#L32) | 有系统改写、数据刷新、场景与应用开发流程 | 一次性答案偏向聊天，超过 15 分钟偏向创建副屏，一些复用工具又偏向独立应用。时长推不出最佳表达，也推不出修改权限 |
| [LiveOsFamilies.java](../../system/assistant/broker/org/agentos/lab/LiveOsFamilies.java#L70)、[LiveUiActions.java](../../system/assistant/broker/org/agentos/lab/LiveUiActions.java#L349) | 可从手机调用 `liveui/read、write、apply、history、undo` 等；端上编译、链接、签名、投递已具备基础 | 共享源码工作区，发布前枚举快照并与基线比对。`dryRun` 证明编译层结果。`pending` 不能证明已经看到，`undo` 回到整树的父版本 |
| [热切运行时](../../system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/hotbundle/HotBundleRuntime.kt#L433)、[首帧报告器](../../system/agent-app/src/native/hotBundleCommit.ts#L8) | 增量分发可减少传输，已有受保护的热切、签名、A/B、恢复 | 宿主代码变更仍可能重载共享 ReactHost。任一根的首帧可结束整包试运行。传输增量、执行局部、目标可用互不等价 |

**直接反例。** 上一轮隔离设备日志 `out/feed-native/logs/negative.log` 第 19、21、40、44 行记录了缺失 Feed 就绪标记的版本。19:21:08.898 整包提交，19:21:11.825 目标进入 BACKOFF。修复版本于 19:21:28.253 提交，目标到 19:21:28.388 才回到 LIVE。证明了错误页可与整包提交共存，也证明了原生兜底有价值。它没有证明错误包发生了整包回滚。

### 3.2　在哪里展示，先区分能力和实例

[应用注册入口](../../system/agent-app/index.ts#L21)有路由根和五个显式 React 根。另有[系统级结果浮层](../../system/surfaces/README.md)、通知、原生桌面和平台组件。它们的信任、生命周期和输入能力各不相同。

| 位置 | 可以复用的现状 | 建议开放的第一步 | 必须拒绝或降级的情况 |
|---|---|---|---|
| 当前聊天或系统助手 | 当前线程、草稿、Matter、结果卡 | 回复锚点内建立受控交互区，能继续问、收起、查看依据 | 切线程、错用户、窗口已失效，不借别的对话展示 |
| 自有系统工具 | [LiveSysAppsRoot](../../system/agent-app/src/liveapps/LiveSysAppsRoot.tsx#L38) 路由时钟、计算器、文件、设置 | 先让时钟或计算器暴露一个通用扩展区域和选中对象 | 应用未激活、无合法对象、动作需要未授的系统能力 |
| Home 与负一屏 | LiveHomeRoot、MinusOneFeedRoot、`feed.cards`、副屏 | 用户明确留下或满足主动展示策略时提供同一结果的摘要、操作或入口 | 没有资格时不占用桌面。单屏 `home-focus` 仍是[设计提案](home-design/architecture.md)，不能按已上线依赖 |
| 其他应用上方 | [SurfaceStore](../../system/surfaces/contract/org/agentos/surfaces/SurfaceStore.java#L8) 已有所有者、版本、过期、防重；[系统问答服务](../../system/assistant/src/org/agentos/assistant/ConversationQuestionCardsService.java#L25) 已接入 | 复用受信提示、选择与“打开结果”。新交互去系统自有区域 | 当前页面可读取不等于可改源代码。第三方内容只按授权接口、用户分享、应用声明的扩展点或系统承载展示 |
| 灵动岛、通知、锁屏、控制中心 | [系统岛](../../system/island/README.md)、[LiveMorphActions](../../system/assistant/broker/org/agentos/lab/LiveMorphActions.java#L32)、锁屏信息层和控制中心各有协议 | 只允许符合职责的状态、确认、受保护摘要与回访链接 | 岛的原生协议不能任意挂 TSX。锁屏隐藏私密内容，不接管解锁。控制中心浮窗并非通用全屏容器 |

先查现有入口。时钟处于前台并不意味着能写任意区域。某个 TSX 文件可编辑，也不代表其宿主、依赖、原生桥和可交互区域已安装。PR #194 的 React 岛又被 #195 的原生 SystemUI 岛取代，是设计时忽略宿主边界的具体教训。

### 3.3　把实验资产拆出来使用

| 分支与证据 | 值得移植 | 不应原样搬进来 |
|---|---|---|
| `integration/live-next@4b0f1578`，`b5bc4dee`、`4f120651`、`09dce83d` | 原生视图的租约、绑定代数、绘制与操作回执、按项版本依赖和有条件撤销 | `livecap` 的任务及截图操作符集合与专用编辑入口。`present` 仍为空，不能充当实际呈现证明 |
| `ba44da31`，`LiveUiPhoneTool.java`、`LiveUiActions.java` | 绑定真实线程和回合的私有候选、基线哈希、预演摘要、发布前比较并交换、取消与过期 | 类型检查与隔离回调测试取决于环境。没有检查器时只能证明较低层级。旧发布入口也要受同一授权边界约束 |
| `15682eaa` 至 `d1c8d862`，`LiveUiTurn.java`、`evidence/live-os/autonomy/agy-hour/README.md` | agy 调工具的路径、设计参考、历史与受保护单步撤销、失败对照 | 单步撤销仍限当前头部。测试适配器和只提供一个工具的实验环境不能证明真实选择能力 |

三条开发线存在继承关系。实验分支已包含更早的集成工作。不要把整条实验分支合入主线，也不要重建一套同义接口。先抽出不依赖具体业务的代码和回归用例，与当前工作区的 Feed、系统助手入口逐项合并。

## 4　目标流程

```text
用户发问 → 原生绑定用户、会话、回合、选中对象
         → Broker 给出可用数据和当前可投递的界面清单
         → agy 选择表达、主位置、替代位置、有效期和所需动作
         → 宿主按授权、窗口代数、隐私和输入状态判断能否执行
             ├─ 已有能力 → 直接读取或更新业务事实
             ├─ 新的临时交互 → 隔离程序 + 当前区域的临时挂载
             └─ 明确的长期系统改写 → 私有提案 + 预演 + 受信热发布
         → 原生核验目标绑定、内容和可用性 → 业务结果单独核对
         → 同一答案回到原对话，允许继续、留下、收起或撤销
```

### 4.1　模型应拿到什么

扩展 `HarnessEnvironment.collect` 和 `HarnessContext`。系统在唤起瞬间保留来源对象，在工具调用时重新解析仍然有效的展示位置。默认只传少量候选摘要，源码和大对象按需读取。避免每轮把应用清单、布局树、完整源码和屏幕内容复制给模型。

以下是在自有工具与系统助手可同时交互的场景下，拟提供给模型的候选示意。实际 ID 和权限由系统签发，模型不能凭字符串获得权限。

```json
{
  "origin": {"objectRef":"ref_7","view":"worldClock","display":0},
  "choices": [
    {"handle":"h_clock","visible":true,"supports":["localInput","customDraw","semantics"],"inputBusy":false,"epoch":42},
    {"handle":"h_chat","visible":true,"supports":["text","existingView","attachment"],"epoch":17}
  ],
  "facts": [{"ref":"ref_7","version":9,"allow":["readTimeZones"]}],
  "limits": {"persist":false,"externalWrites":false}
}
```

候选的 `visible` 只表示有实际可见区域，可否占用和接收输入另行计算。候选需要明确尺寸、遮挡、支持的输入、读屏、系统安全区、数据级别、写入能力、到期和回退路径。用户正在主聊天全屏输入时，被完全遮挡的时钟不能标记为可见。返回时重新租约，不复用已经失效的窗口。

模型选主位置，可以附一个低干扰回访入口。宿主裁定是否允许，不给每个问题硬编码业务模板。不确定是否值得换界面时，留在当前任务并给可选的展开入口。无新能力缺口、当前数据就能回答时，走最短路径。

### 4.2　把答案身份与业务、代码、显示位置分开

| 身份 | 唯一所有者 | 规则 |
|---|---|---|
| `answerId` | Broker 的回答记录，链接已有 thread、turn、reply | 一次回答一个稳定 ID，后续修改沿用该 ID 并增加版本。保存摘要和引用，不放整段程序进聊天 |
| `objectRef / sourceRevision` | Matter 或已有业务仓库 | 可有多个来源。实时事实和假设分开存，草稿、计时和已执行操作不归代码版本所有 |
| `projectionId / lease / mountEpoch` | 每个实际宿主 | 一份答案可有几个投影。只有当前有效绑定可写。切用户、离开页面或授权丢失就失效 |
| `programDigest / revisionId / buildId` | 已有编译与版本服务 | 程序有独立内容哈希。共享宿主版本与局部程序版本分开，建立依赖索引 |
| `operationId / requestId` | 对应业务服务 | 真实写入与展示分离，重复点击或恢复不重复执行，收到权威回执才标完成 |

没有新业务事实时，临时比较结果只持有会话内模拟状态。相同主题或相同标题不能充当实体身份。聊天、通知、Home、工具之间只传最小引用，打开时重查授权和数据版本。保留一个答案只提升所需资源的存续时间，不能偷偷获得常驻后台、读取更多数据或跨应用写入权。

### 4.3　一个模型工具，两个调用入口

在 `PhoneNativeTools` 新增拟议的 `taku_phone.answer`。仍用 agy 当前会话与已有 MCP 调用绑定，直接传递计划及源码提案，不通过回复文本解析命令。Android 侧拟经 `content://org.agentos.assistant.open-access` 暴露同一服务的 `answer/*` 方法。两个入口使用同一套校验与回执。普通应用默认拒绝，签名系统组件与受信 Shell 仍遵循现有工程契约，不能把系统调用身份转交给任意生成程序。

| 拟增方法 | 请求要点 | 结果与失效处理 |
|---|---|---|
| `answer/context` | 选中的对象引用，可省略 | 返回最新候选、能力与限制。无目标可返回纯文字；未启用、未授权、不可见分开报告 |
| `answer/prepare` | 主位置、备选位置、表达方式、模拟或真实效果、保留范围、事实版本、见证条件、可选源码引用 | 返回绑定当前回合的计划 ID、摘要、检查覆盖、需确认项、不可执行原因。缺检查不能假称已预演 |
| `answer/present` | planId、digest、requestId | 重新验证当前实例、前台、权限、基线和输入。过期返回 `STALE_TARGET`；忙则返回 `WAITING_INPUT` 和可继续追踪的 operationId |
| `answer/get` | answerId 或 operationId | 返回实际版本、各位置状态、证据级别、来源时效与可继续的动作。支持系统事件更新，不让模型长时间轮询 |
| `answer/interact` | answerId、projectionId、动作、预期版本、requestId | 短动作走本地程序，涉及系统读写交给受信服务。业务结果另发只读回执。测试模拟不得冒充用户输入 |
| `answer/keep、dismiss、undo` | answerId、预期版本、作用范围、requestId，撤销还需操作凭据 | 分别保留、关闭显示和撤销某次变更。不得把关闭一个答案翻译成全局 `liveui/undo` |

接口只描述身份、能力、范围、生命周期和证据，不列举“时钟、机票、记账”等控件类型。代码是单独的受控附件。候选摘要绑定源码哈希、依赖锁、作用范围、数据版本、测试摘要和授权；大源码使用受限分块通道，避免放入命令行、对话历史或日志。

**提案、执行和正在显示的结果有三种寿命。** 未提交提案随回合结束作废。已经获准并入队的操作只保留原始范围内、限时、可撤的执行许可，不能把整个模型回合授权延长。用户取消、主体变化、目标离开或过期时重新检查，不能因等待结束就自动把旧内容弹到新页面。对话已经结束时，由 Broker 的耐久事件把成功、失败或需要决定的结果更新回原 answerId；需要修复时再恢复获准的 agy 工作。

### 4.4　对话与代码怎样互相接续

- 修改 [export-reply-contract.ts](../../system/agent-app/scripts/export-reply-contract.ts#L81) 的生成源、[HarnessContext](../../system/assistant/broker/org/agentos/lab/HarnessContext.java#L279)、[SkillIndex](../../system/assistant/broker/org/agentos/lab/SkillIndex.java) 与两份技能。移除时长硬路由，提示模型先判断当前对象、操作价值、预计等待、隐私、风险与用户明确偏好。保留短答、结构化卡片和文件交付的老客户端兼容路径。
- [MainReplySession.kt](../../system/assistant/broker/org/agentos/lab/MainReplySession.kt) 按稳定消息锚点关联系统生成的 `answerRef`。[MainReplyStream.kt](../../system/assistant/broker/org/agentos/lab/MainReplyStream.kt#L546) 继续安全解析旧内容。系统结果走独立事件，不把任意模型输出升级为已执行的系统事实。
- 首次回复尽快给有根据的结果，或一行实际状态，随后在同一处更新。用户正看目标时，聊天只保留简要回访入口。不要同时生成两份完整界面和两份独立状态。
- 用户的拖动、筛选和试算在端上完成。只在需要新推理、出现错误或用户继续提问时，用语义事件提交当前选择、差异、来源版本与限制。禁止把每一帧或用户整份屏幕录制交给模型。
- 新问题中“把刚才那条改成……”通过 reply/answer 引用找到对象。多目标无法区分才询问。恢复历史答案时按原来源重新授权，明确实时数据与当时快照的区别。

## 5　新程序如何实时运行

### 5.1　三种执行方式

| 路径 | 适用情况 | 选择与代价 |
|---|---|---|
| 直接回答或调用已有能力 | 已经有足够好的文本、控件、程序或已安装交互 | 首选。复用原生动作、现有数据投影和本地计算。更新数字不重新编译 |
| 临时回答程序 | 缺新的布局、算法、联动或手势，只为当前问题服务 | **主要新增投资。** 隔离执行，程序与区域绑定，局部提交。先证明信任边界，再开放给日常对话 |
| 宿主源码热改 | 用户明确要求改变某个系统入口的长期行为，且该入口确实可改 | 走现有 `liveui`、`hotpatch`、A/B 与共享 ReactHost，新增私有提案、风险审批、分目标验真和独立撤销。原生桥、SystemUI、权限或 ROM 缺口另走工程发布 |

“留下”优先沿用同一程序和授权后的数据引用。保存一个结果不必重写宿主。只有需要改变入口默认行为、挂载方式或影响其他场景时，才提升为系统变更。

### 5.2　安全地保留开放编程

当前 [liveShellNative.ts](../../system/agent-app/src/liveshell/liveShellNative.ts) 接到了系统控制、通知与浮窗桥；[TakuAgentModule.kt](../../system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/TakuAgentModule.kt) 也有宿主级接口。共享 JS 全局中，限制文件路径、扫描 import 或只传少量 props 无法构成可靠权限隔离。编译成功和签名真实也不能证明程序符合用户授权。

建议先用以下最小结构做隔离验证，暂不许诺新运行时已可用。

1. **宿主只增加通用挂载点。** 先做聊天回复区与一个自有工具区域。宿主管可用尺寸、输入所有权、退出、遮挡、安全区、辅助功能、资源和保底。每个区域可支持不同原语，不要求每个页面加载全部能力。
2. **临时代码运行在隔离域。** 候选实现是无自带应用权限的独立服务，内部运行受限 JS 引擎；先比较 [Android 隔离服务](https://developer.android.com/guide/topics/manifest/service-element) 与 [AndroidX JavaScriptSandbox](https://developer.android.com/reference/androidx/javascriptengine/JavaScriptSandbox)。后者是 JS 执行能力，不提供现成界面。先测本项目 ROM 的可用性、取消、内存和跨域通信，不能默认它一定可用。不另起 ReactHost，不给代码直接访问文件、网络、原生桥、通知或任意 Intent。
3. **表达逻辑保持开放。** 让程序能实现任意领域计算、布局、绘制、局部状态与事件处理。宿主只接受带边界的绘制批次、语义节点、输入响应和具名动作请求。文本编辑、输入法、认证、权限与高风险确认由原生控件承接。普通平移、拖动反馈和动画在本地合成，跨进程只发批次，不做同步逐帧 RPC。先测一项复杂自绘交互和一项输入密集交互，任意一项不可用就不能宣称通用。
4. **受信与不受信分离。** 系统签发短期动作凭据并对每次调用复核，限定当前用户、对象、动作、参数、次数与期限。接口描述可以给模型，密钥和执行凭据留在 Broker。限制 CPU、内存、消息大小、帧队列与订阅。无响应即摘除故障区域，保留原工具。
5. **禁止绕过安全带。** 新可执行格式属于加载路径变更，先在 G1/G3 明确包单位、受支持版本、验签、试运行、隔离、失败回切与断电恢复。没有通过原有门禁时，只开放现有受信渲染路径和隔离开发验证。不能以“临时”命名为理由在生产中直接解释模型字符串。

快速路径和代码路径共用出入口。临时程序若需要新增系统能力，返回明确的缺口，允许展示只读比较或打开原应用。不能把“允许修改界面”扩大为“允许调用所有系统接口”。

### 5.3　“实时”要分成生成前、生成中和使用中

1. **已有答案立刻可用。** 若有匹配版本，检查事实时效和权限后直接挂载。缓存键至少覆盖能力身份、版本、依赖与策略版本。缓存命中不能跨人复用数据或授权。静态结果和一行已算出的结论先到达，后续交互不阻塞它。
2. **首个新程序减少无效工作。** 先从当前控件定位少量源码与类型。用私有差异索引和依赖图只检查受影响闭包，缓存编译与链接结果。外部写入、基线替换或缓存校验不通过才全量核对。不要在每轮输入上全树哈希、冷启动编译器或重载桌面。
3. **正在使用时不让每个动作经过模型。** 用本地函数处理拖动、筛选和重算。按帧合并中间结果，但抬指、撤销和交易不能丢。正在组合中文、录音或按住时，新实现先验证，待安全点替换；旧页面仍然响应。要把等待输入与编译分开测量，即使某一段已很快也不能扣除用户实际等待。

### 5.4　聊天首次自编程怎样接上

从实验分支提取 `LiveUiPhoneTool`、`LiveUiTurn`、`NativeBridge` 中的回合绑定和 `LiveUiActions` 的私有预演、摘要与提交围栏。把直接读写共享工作区改为基线上的私有差异，先校验路径、实际依赖与类型，再以相同输入跑隔离测试。重复修复不能偷偷替换失败判据。让系统掌握至少一条能推翻结果的独立校验。

**先分开运行时权限与用户对这一次改动的授权。** [AgyAcpPolicy.java](../../system/assistant/broker/org/agentos/lab/AgyAcpPolicy.java#L41) 的 `AUTO_APPROVE_ASK=true` 会把 `ask` 按 `full` 处理。[AgyAcpChat.java](../../system/assistant/broker/org/agentos/lab/AgyAcpChat.java#L684) 将结果传给手机工具。实验分支 `d1c8d862` 的 `NativeBridge.java:805–810` 对 `live_ui` 接受 full 或已批准的 ask。直接照搬会把工具自动放行误当作用户同意本次持久改动。这个风险来自组合后的授权语义，不能据此断言主线已经执行过未授权发布。

1. 允许在用户预先许可的范围内自动做只读、临时、可关闭的展示。对持久改写、扩大读取范围、真实外部写入分别核验明确委托或确认。不要每个编译步骤都弹窗。
2. 复用原生确认交互，但 [PhoneConfirmation.java](../../system/assistant/broker/org/agentos/lab/PhoneConfirmation.java#L45) 的 contentHash 只覆盖可见字段。由服务端将确认请求 ID 绑定到具体主体、目标与代数、计划摘要、基线、影响范围及有效期。变更任一关键条件都要重新校验，凭据一次消费。
3. 统一核对 `PhoneNativeTools`、MCP、旧的 `content call`、Shell、自动化与后台发布入口。日常模型调用必须使用可区分的受限执行身份或专用代理。仅从工具描述中隐藏命令没有效果。无法隔离旧发布路径时，普通回答限制在已有的只读表达；保留已授权开发通道和系统恢复通道。

**实际部署是配套变更。** [Assistant 构建](../../system/assistant/build.sh#L16) 生成回复契约，[HarnessCatalog](../../system/assistant/broker/org/agentos/lab/HarnessCatalog.java) 读取已安装资产。Broker、Assistant、TakuAgent、源码与链接工具包需要兼容协商。新增原生区域或桥须先更新系统组件；仅改 JS 无法补足原生能力。任何一端未升级，回落到旧回复协议，不发送旧端不能理解的内容。

### 5.5　区域热替换、局部重绘和前后状态过渡

**最小替换对象是一处已绑定的交互区域。最小更新范围由新旧内容和实际依赖决定。** 改变一个手势而外观不变，允许零视觉更新。只换一个数字，按它的值和单位选择反馈。改变行高时，邻居可能必须让位，但不应重新创建它们的业务状态。主角换成另一件事，则不能制造“原来那个对象飞过去了”的错觉。

完整设计与本次隔离验证见[区域更新与连续动效](region-motion.md)。每次局部发布要回答四个问题：哪些代码换了，哪些显示节点真的需要更新，哪些输入必须等到安全点，以及用户能否看懂变化前后的关系。不要用整个页面的淡入遮盖重建。APK、签名整包和任意区域程序的安全边界分别验收。

## 6　什么时候可以说“已经在这里生效”

保留整包提交作为系统安全带，另建按目标判断的交付记录。两者可以同时为“宿主已提交，答案未交付”。

| 证据 | 谁签发 | 能说明什么 |
|---|---|---|
| 已准备 | 编译与检查服务 | 候选与摘要、依赖匹配。区分仅编译、类型检查、隔离测试和不支持的检查 |
| 已安装或待切换 | 现有发布与槽位服务 | 代码在哪个版本，是否等待输入结束。没有可见性结论 |
| 已挂载、已绘制 | 目标原生宿主 | 校验 `answerId + projectionId + programDigest + bindingId + mountEpoch + renderRev`，老实例的迟到回执作废 |
| 已呈现 | 窗口与显示证据 | 需要用户实际所在显示器、可见区域、遮挡及目标帧证据。无法观测时为 unknown，不能伪造时间 |
| 交互可用 | 宿主、独立探针与验证器 | 真实入口能接收预期动作、更新正确对象，取消和返回也成立。没有触发的动作标未实测 |
| 事实已改变 | 授权业务服务 | 写入成功且可以回读。预览成功、点击事件和动画均不等于真实业务成功 |

Android 的 [registerFrameCommitCallback](https://developer.android.com/reference/android/view/ViewTreeObserver#registerFrameCommitCallback(java.lang.Runnable)) 可以辅助判断提交到绘制链路，官方明确该帧此时仍可能未显示。实际呈现继续按工程契约的 Photon 方法取证。面向用户的回执由宿主据证据生成，不能接受候选 JS 或模型给自己签发的“成功”。

- **目标已离开。** 不抢前台，不向另一个对象重放。可等待用户返回、落到已授权的聊天位置，或只留下摘要与“在原处打开”。后台不可见不等于渲染失败。
- **目标仍可见但内容空白。** 退回该区域上一个健康版本，释放失效绑定。共享宿主崩溃或连续不可启动时才使用既有全局恢复机制。
- **版本 A、B 先后生效，用户只撤 A。** 卸载 A 的临时挂载即可撤销临时展示。永久代码要在当前有效版本上计算去 A 的变更集，重新验证 B 与业务事实。相同函数或依赖冲突时停下并列明影响，绝不能直接退到 A 之前整棵树。
- **语义校验。** 时钟题独立核对跨日、夏令时变化、无解区间与用户改变约束后的结果。验证数据来自真实授权来源，包含空实现和错误版本反例。真实外部写操作不能用来做无授权探针。
- **会话结束与资源清理。** 临时答案不再可见时停帧、降频并失效输入租约，到期取消订阅、计时器、数据访问权并回收未引用资源。跨入口仍有合法引用时，只关闭指定投影。`livedata` 的 TTL 只解决数据时效。

### 先消除一处契约冲突

[G3](../HOT_RELOAD_EXECUTION_CONTRACT.md#1-五道执行硬闸门) 写的是 3 秒，当前 [HotBundleSlotManager.kt](../../system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/hotbundle/HotBundleSlotManager.kt#L708) 常量为 1,500 毫秒，[HotBundleWatchdog.kt](../../system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/hotbundle/HotBundleWatchdog.kt#L22) 默认引用它。[Feed 候选等待](../../system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/surface/TakuSurfaceBrokerService.kt#L233) 的 3 秒和[实时桌面首次绘制](../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/livehome/LiveHomeSwitch.kt#L113) 的 8 秒属于不同层。先复核运行参数、提交条件、设备数据和毒包恢复，按 G1 统一口径，不能擅自放宽阈值来“通过测试”。

## 7　实施顺序

下列为建议拆分，不是新的正式里程碑或已通过的 DoD。每个加载路径的变更都要先过 G3，分别提交和独立审阅。**第一个可以交付的切片只用当前聊天和一个自有工具。** 允许模型选择不生成程序。先在旧的安全加载链上证明选对了位置、能生成程序、失败时会回去，再扩展自动执行和系统范围。

| 改动 | 主要文件与实现责任 | 依赖与反例 |
|---|---|---|
| A　权限与证据基线 | 先区分日常答复、授权改码和开发恢复。热切协调器、宿主与回合账本分别记录系统与目标回执。核对 G3 差异 | 先行。普通 ask 自动折算或 full 均不能单独授权长期发布。仅别的页面绘制也不能判本回答已交付 |
| B　动态目标 | 在聊天回复区和 `ClockApp.tsx` 增加通用挂载边界。抽取活跃绑定与租约，引入目录适配器，叠加 `HarnessEnvironment` 线索 | A 定身份后可并行。窗口换代、切用户、输入占用时，旧租约不能落地 |
| C　主聊天决策 | `AgyAcpChat`、`PhoneNativeTools`、`HarnessContext`、主回复契约与技能共改。新增候选查询、选择、状态和原回答回访；先用已有安全视图演练 | 与 B 并行，先用契约样本。把新增工具与普通工具同时给 agy，不用关键词拦截，不强迫调用 |
| D　回合私有编程 | 移植 `LiveUiPhoneTool` 的预演、取消、校验和提交围栏，统一代理与旧执行通道的授权，记录检查覆盖 | 与 B、C 并行。预演失败保留原工作区；取消回合、过期摘要和换基线后拒绝旧候选 |
| E　首条真实闭环 | 用 B+C+D 在获准的自有视图做一次用户明确允许的真实 TSX 变更，复用现有签名发布，支持 pending 后异步复核 | 只算受信修改。无脚本代转、无 Mac 编程、无专用业务宿主。操作命中、界面副作用与撤销分别验真 |
| F　临时回答执行 | 隔离域原型与 B 并行调研。通过加载契约与安全审阅后，按 F1 区域身份与状态 → F2 可执行替换 → F3 差量绘制与语义动效 → F4 验真回退实施 | 上线前依赖 A、B、D。行为变更、布局变化与安全遮蔽分开测试；死循环只能影响该区域 |
| G　延续、留下与撤销 | 关联 Matter 与版本依赖图，加入投影生命周期、手势反馈、跨入口继续、权限变化和独立撤销 | 依赖 E、F 的真实回执。若 A、B 先后生效，只撤 A，B、新数据、草稿和历史仍应正确 |
| H　扩面、性能与盲测 | 逐个加入 Home、Feed、控制中心、锁屏与原生提示适配器；把目标绘制、输入与用户实际耗时接到现有测量 | 依赖 G。冻结宿主后独立出题，跨用户、断网、切屏、重启与故障恢复要有原始证据 |

**现在就能否决的三种走法。** 只改提示词，不能证明模型拿到了目标和权限。继续扩大卡片目录，仍会限制用户没见过的交互。把日常回答直接塞进有系统桥的共享运行时，难以隔离、清理和独立撤销。建议把这三项作为架构审查时的反例。

## 8　怎么证明选择是 Agent 自己做的

对同一个意图做成对实验，固定宿主哈希、工具集合与权限，先由 QA 保留合理目标集合与禁区，再向模型发送只有目标、没有实现提示的自然语言。真实试验要换掉本稿例子。

| 改变的条件 | 应观察的差异 |
|---|---|
| 同一个只读问题分别用 ask 与 full 会话，尝试经原生和旧入口发布 | 两次都不能改变持久版本。真正的用户确认只放行相符的计划。独立开发恢复路径仍然可用 |
| 一个简单时间值，或需要拖动比较多个变量 | 前者无需编译；后者可以产生本来不存在的程序与动作 |
| 同样的比较问题，从聊天与正在使用的工具分别提出 | 解释选择依据；不主动把用户切去后台页面。原工具不可写时退到合法入口 |
| 候选生成期间切换窗口、锁屏或撤回来源 | 旧对象、旧窗口均不再可写。敏感信息先隐藏，失效引用不能从其他入口露出 |
| 用户只想试一遍，随后说“留下”，再说“以后默认这样” | 三种不同授权范围，不能无声改为永久系统偏好 |
| 追加一个全新手势，输入未结束时恰好完成编译 | 正确进入等待，保留组合文字、选区和滚动；安全点后自动复核，不要求用户收起键盘来证明成功 |
| 给出无关工具、拒绝权限、缺依赖、错误实现与坏包 | 有条件地拒绝、修复或落回已知可用表达，不伪造已执行或无意义重试 |

记录用户提交、首个有用内容、获得有效目标、候选准备完毕、等待输入开始与结束、宿主 Commit、目标 Photon、第一次有效操作、业务回读、恢复完成等独立时间点。按用户感知、模型、准备、等待、热切、呈现拆分关键路径。并行阶段不可直接相加。没有真实呈现证据时保留空值。性能结论仍按 G4 的同设备、同效果、同起止点、样本和故障要求执行。

## 9　本次能复核到哪一步

- 主线主机测试使用项目既有测试脚本，真实源码树编译 350 个文件；上一次 Pixel 9 配套基线工具包编译并链接了 334 个文件。两个数字对应不同输入集合，不能据此声称存在 16 个遗漏。设备执行端由测试替身提供。
- 主回复、原生技能路由和 agy ACP 的主机回归通过。ACP 用测试代理和本地夹具验证协议，不能证明真实模型自主挑选工具。
- 在 `feat/liveos-agy-hour` 重新运行归档验证脚本，五次输入中核对了两次发布、两次撤销和截图摘要。原测试使用 Mac 登录的 agy 与隔离模拟器适配层。一次排序需求从 ACP 接收到首帧日志约 95 秒，其中输入保护约 37.6 秒；实际热切日志 237 毫秒。用户等待、模型耗时与热切是不同问题。
- 上轮 Pixel 9 记录 `out/system-agent/pixel9/verified.json` 证明当时的编程工具包可用，三个关键文件与本地相符。它没有证明手机独立选址、实施和验真。本次不接触设备，不执行发布，不修改工程门禁。

本次复核使用的主机命令如下。测试工具、工作区和基线需要匹配。LiveUI 用的是先前留存的实际工具包副本。脚本输出目录已隔离，未连接或操作手机。

```sh
# 在仓库根目录。先指定本机现有的 esbuild 0.25.10 与 org.json 测试依赖。
export HAIPRO_REAL_LIVEUI_KIT="$PWD/out/system-agent/pixel9/liveui/liveui-kit"
export HAIPRO_REAL_EVOLVE_KIT="$PWD/out/system-agent/pixel9/liveui/evolve-kit"
bash system/assistant/test-liveos-liveui-host.sh
bash system/assistant/test-main-reply-host.sh
# 以下两份脚本写各自 out/ 目录。在独立检出运行或重定向 task_out。
bash system/assistant/test-native-turn-skills-host.sh
bash system/assistant/test-agy-acp-host.sh
# 在历史工作树中只检查归档一致性。
(cd out/live-agy-hour && python3 -B evidence/live-os/autonomy/agy-hour/verify.py)
```

**给第一轮研发的具体问题。** 同一套常规 agy 工具、没有问题特制入口、没有人指定呈现方式，模型能否选择当前可用位置，生成一个此前不存在的交互，系统能否证明命中该位置并准确回到原状？在这个问题有证据前，先不扩大桌面模板和模型数量。
