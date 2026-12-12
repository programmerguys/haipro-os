# 下一代 LiveOS 技术架构与八个 PR 实施方案

**方案评审稿 · 2026-12-13 · HaiPro OS · [main @ b61e3f26](https://github.com/programmerguys/haipro-os/tree/b61e3f261cf3de9624f645f20dc2f0ebc39edacd) · [#196](https://github.com/programmerguys/haipro-os/pull/196)**

> 这是 #196 时的原始设计。开发验证见[集成记录](status/next-integration.md)。第 6 节展示拟议协议，实际命令与字段以[预装说明](../../system/assistant/assets/skills/haipro-live-os/references/livecap.md)为准。
>
> 下一版只验证一个核心承诺。用户能给正在运行的一类对象增加行为，修改立即可见，工作继续，单独撤销后事实仍在。以两项真实 Agent 任务为主路径，再用一张已有来源的截图验证复用。

文中 PR1–PR8 是实施顺序的逻辑编号，不占用 GitHub 号码。`livecap/*`、新字段、文件名、里程碑和耗时均为提案。当前可用命令单独列在第 8 节。本稿不变更现行[热重载执行契约](../HOT_RELOAD_EXECUTION_CONTRACT.md)与[项目工程约定](../../AGENTS.md)。实施时 PR1 按 G1 将获采纳的指标和范围写入执行契约，后续 PR 引用同一条目，状态与证据按 [LiveOS 既有约定](status/README.md)逐项登记。

## 1. 版本目标与范围

### 1.1 从用户动作倒推架构

1. 在「全部任务」选择正在运行的 A、B。两项工作可以属于不同对话，但必须在调用者当前获权的工作范围内。系统显示各自的真实来源、回合、进度及可比较性。
2. 通过「修改这里」或 Agent 表达「先完成的先别单独弹，两项都结束后对比结论，只列不同点。需要我决定或失败仍然告诉我」。预览会改变的行为，并说明哪些表面做不到。
3. 用户把行为用于本组，也可以保存成同类任务可选的动作。保存动作不会替所有未来任务擅自配对。原任务不停、不重发、不受比较失败影响。
4. 在 A 完成、B 仍运行时，把规则改为「结论一致时只留一行」。B 返回后，结果按最新有效规则生成一次。缺全文、无法证明独立或结论不可比时，明确列出缺口。
5. 单独撤去这项能力。任务、已有结果、实际答复和未发草稿仍在，后续提醒恢复原策略，过去压下的提示不补发。
6. 使用同一个对象注册、局部呈现、编辑、历史与撤销机制，为已保存截图增加「带来源引用」。只生成可编辑草稿，发送仍归用户。

**必须通过的区分性测试**。在构建后才给出一个新组合，例如「两个都结束且证据齐全时只列冲突，切换成显示全部，随后只撤显示范围」。校验安装前没有对应能力定义，记录新定义摘要与执行计划，关网后仍能执行本地规则。换两条不同内容、不同 ID 的真实任务再做一次。预制比较页、固定命令别名和探针任务均不能独立通过。

### 1.2 架构选择

| 备选 | 能解决的问题 | 不足与决策 |
|---|---|---|
| 继续主要依靠 TSX 整包热切 | 新代码表达能力强，复用手机编译与签名 | 需要重建 JS 实例，状态迁移范围大。保留给超出已有控件和运算能力的修改 |
| 对象、声明式行为、固定宿主、按需源码热切 | 同一种动作可复用，局部改动能保住输入，可逐项撤销 | 需要稳定身份、版本裁决和历史。**本轮选择** |
| 把每个应用或组件都变成独立可热换运行时 | 隔离彻底 | 引入资源所有权、跨进程输入和大量兼容成本，部分做法与单 Host 约定冲突。本轮不做 |

**边界**。首版只做 Task、Notebook Screenshot 和已接入的自有表面。定义能组合现有算子、动作、条件和布局。缺少新算子时走已有 `liveui/*` 或宿主升级流程，清楚报告范围。保留 SystemUI 唯一挖孔岛、原生救援磁贴、黄金壳、试用熔断及普通应用权限中心。不改第三方内部代码，不扩展相机或跨机硬件，不开第二个 ReactHost，不把开发态 Fast Refresh 引入生产。界面修改可以撤销，已经提交到外部世界的动作不能假装被撤销。

## 2. 排期、依赖与代码所有权

### 2.1 五个集成阶段

| 阶段 | PR | 必须已合入 | 主责与输出 | 建议开发量 |
|---|---|---|---|---|
| A | PR1 | 无 | Broker 与运行时。可靠回执、场景原子写、公共协议和测试样本 | 6–9 人日 |
| B | PR2 | PR1 | 对象与运行时。Task 解析、能力定义、双入口、稳定挂载接口 | 5–8 人日 |
| B | PR5 | PR1 | 策略与 Home。决策表记录、解释、回放、通知选择 | 5–8 人日 |
| C | PR3 | PR2 | 局部渲染。GenUI 任务区域、增量通知、呈现回执 | 4–7 人日 |
| C | PR4 | PR2 | 输入与状态。安全切换、草稿、手势、音频连续性 | 5–8 人日 |
| C | PR7 | PR2、PR5 | 个人版本。能力依赖图、选择性撤销、恢复 | 5–8 人日 |
| D | PR6 | PR3、PR4、PR5、PR7 | 交互与接入。修改这里、试用、保存、撤销 | 5–8 人日 |
| E | PR8 | PR6 | 产品集成。两任务比较、第二对象、发布验收 | 7–11 人日 |

依赖列为直接接口依赖。PR6 显式依赖 PR5 的回放接口，即使 PR7 也依赖它。编号按功能保持，**PR7 要早于 PR6 完整集成**，用户第一次保存修改就能撤回。允许 PR6 提前做交互稿和静态测试，正式写入口等历史服务就绪。

```text
PR1 ─┬─ PR2 ─┬─ PR3 ──────────────────┐
     │       ├─ PR4 ──────────────────┤
     │       └─┐                      ├─ PR6 ─ PR8
     └─ PR5 ───┴─ PR7 ────────────────┤
        └──────────────────────────────┘
```

总计 **42–67 人日**。按上述依赖，假设三路开发可并行、各阶段有可用测试环境，取每阶段最长开发量相加，工期约 **28–44 个开发日**。这是拆包估算，含作者测试，不含独立 QA 排队、真机串行排期、基础 ROM 缺口与外部模型接入。PR2、PR5、PR4、PR7 都可能落在关键路径。两人时先保证 PR3/4 能集成，第三条线 PR7 不得拖到 PR6 合并后。若只有一台 Pixel 9，主机与独立 AVD 可并行，真机用不同时间窗，按实际构建 SHA 排队，不共享热槽结果。

### 2.2 谁改共享文件

| 共享边界 | 唯一负责的 PR | 其他分支如何开工 |
|---|---|---|
| `spec/live-capability/` 下的 envelope、错误码、固定时钟与任务样本，`LiveOsFamilies.java` 家族与操作名 | PR1 | PR1 先交一笔独立契约提交供评审。其他人可用同版夹具开发，协议未就绪的动作返回不可用 |
| `AgentGatewayProtocol.kt`、`AgentGatewayProvider.kt`、`src/native/agent.ts`、能力仓库接口和对象分发 | PR2 | 预留全部操作白名单与功能发现。PR5 只实现现有策略族和独立决策服务，不需要 PR2 的 GUI |
| `TaskRunSheet.tsx` 结构接点、`AllTasksSheet.tsx` 操作入口、`AgentChatScreen.tsx` 的回调边界 | PR2 | 先落默认空的区域和入口。PR3 写 `TaskCapabilityRegion`，PR4 写 `useTaskContinuity`，PR6 写 `EditTargetMenu`。PR2 的默认空实现分别位于三个独立文件 |
| `DecisionTable.java`、决策回放、`FusionNotchReducer.kt`、`NotchPart.kt`、共享内核镜像补丁 | PR5 | 冻结 `decideWithTrace`、`groupDisposition` 与回放夹具。PR7 依赖策略摘要，PR8 仅提供组成员与状态 |
| 能力历史与核心恢复接口 | PR7 | PR2 已提供不可变定义、当前根与版本比较写入。PR7 增加历史索引、反向依赖、恢复与收集，PR6 只消费 |
| 任务组合执行器、比较器与 Notebook 适配器 | PR8 | 三个包可以从 PR2 的接口并行开发，PR8 内按执行器、适配器、集成测试分提交，合并成一个可拆回的里程碑 |

按现行 G1–G5 执行。PR1 先统一验收口径。每个里程碑单 PR，作者不能自合，独立 QA 按对应条目留下复核记录。涉及加载的改动保留 A/B 槽与 Watchdog，运行四类毒包及断网、截断、断电恢复。未满足条件在状态页标明未通过，不用主机证据替代真机。

每条线用独立 worktree、输出目录、模拟器序列号与证据目录。依赖未合并前只用一次性集成分支联测，正式 PR 从包含直接依赖的 main 建基线。每次重新同步都记录新 base/head，重跑受影响的契约及交叉测试。公共协议若要破坏性变化，由所有者先改版本和双读测试，消费者再切换。不得把两个未合并分支的本地组合结果算成主线通过。

**每个 PR 都要同时交付**功能代码、正反例、同一数据源的 Agent 读写入口、预装说明、开关或回退路径、状态记录。新文件建议放在 `docs/live-os/status/N1.md` 至 `N8.md`，各自记录审阅者、构建 SHA、测试命令、证据和未验项。预装说明在 `system/assistant/assets/skills/haipro-live-os/references/` 拆分，入口索引由 PR1 统一接线，未实现项写明不可用，避免多路改同一个文件。

## 3. 对照主线的架构决策

### 3.1 现有实现和真实缺口

下列链接均指向本仓库现有文件。实现 PR 中的短文件名按以下目录定位。

| 代号 | 目录 | 重点 |
|---|---|---|
| B | [Broker](../../system/assistant/broker/org/agentos/lab/) | `LiveOsFamilies`、`HaiproControl`、Fusion 任务、补丁服务与账本 |
| A | [Assistant](../../system/assistant/src/org/agentos/assistant/) | Agent 开放入口、授权与签名 Gateway |
| J | [Agent App](../../system/agent-app/src/) | 任务列表、详情、状态、GenUI、原生调用 |
| K | [Agent 原生模块](../../system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/) | 热包、状态、GenUI、数据与岛 |
| H | [Home](../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/) | Fusion、手势、音频保持、旧回复卡 |
| P | [共享内核](../../system/live-kernel/java/com/haipro/live/policy/) | 策略解析、运行、回放 |
| N | [Notebook](../../system/notebook/src/org/agentos/notebook/) | 截图、来源状态、只读引用 |

| 证据 | 直接影响 |
|---|---|
| [EvolveLane.OverlayLane](../../system/assistant/broker/org/agentos/lab/EvolveLane.java#L430-L440) 主要区别 rolled_back，补丁服务的 [currentSet](../../system/assistant/broker/org/agentos/lab/OnDeviceHotPatchService.java) 会优先取 pending | 修复回执同时修复当前态回读。否则重启后对账仍会误认候选态 |
| [LiveMorphActions](../../system/assistant/broker/org/agentos/lab/LiveMorphActions.java#L190-L225) 连续写两次，[LiveDataActions](../../system/assistant/broker/org/agentos/lab/LiveDataActions.java#L93-L165) 每次写即时持久化和派发 | 63 个主题占用时，可能写成场景、写不成上下文。清退也必须原子化 |
| [projects.ts](../../system/agent-app/src/model/projects.ts#L678-L702) 在本机用项目任务 ID 充当 threadId，导入会话另有前缀。[FusionTaskSources](../../system/assistant/broker/org/agentos/lab/FusionTaskSources.java#L128-L161) 从请求目录取任务 ID | 不把一条 UI 行直接等同一次任务执行。先解析，再绑定回合 |
| [FusionTasks](../../system/assistant/broker/org/agentos/lab/FusionTasks.java) 与 [CodexAppServer](../../system/assistant/broker/org/agentos/lab/CodexAppServer.java#L1039-L1070) 的结果口径不同。[AgyAcpChat](../../system/assistant/broker/org/agentos/lab/AgyAcpChat.java#L693-L710) 允许多项任务共用同一回合 | Fusion 近况可能过期、截短或只有完成提示。两个任务 ID 也可能只有一个答案 |
| [DecisionTable](../../system/live-kernel/java/com/haipro/live/policy/DecisionTable.java#L21-L31) 返回首个匹配输出，[PolicyReplay](../../system/live-kernel/java/com/haipro/live/policy/PolicyReplay.java#L120) 只接受 FSM | 增加同次求值的决策记录和纯函数回放。不能拿输入法的回放结果替代岛准入 |
| [NotchPart.reveal](../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/fusion/notch/NotchPart.kt#L34-L51) 通过合成输入决定是否沿用旧卡 | 单纯把岛输出设成 none 可能使 [AssistantSession](../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/AssistantSession.kt#L325) 重新展开旧卡 |
| [GenUiSurface](../../system/agent-app/src/genui/GenUiSurface.tsx) 依赖 JS 提交，[GenUiSurfaces](../../system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/genui/GenUiSurfaces.kt) 管理进程内存储 | 本轮使用可信应用内 JS 桥。挂载后局部更新，整包重载仍需安全边界 |
| [hotBundleCommit](../../system/agent-app/src/native/hotBundleCommit.ts) 任一根可报首次心跳，[LiveUiActions](../../system/assistant/broker/org/agentos/lab/LiveUiActions.java#L419-L423) 的 firstFrameMs 是倒减估算。[#140](https://github.com/programmerguys/haipro-os/pull/140) 有正常提交却空白的设备记录 | 运行时存活、指定内容可见、指定动作可用分开验。不能把心跳当目标成功 |
| [FusionSavedActions](../../system/assistant/broker/org/agentos/lab/FusionSavedActions.java#L52-L63) 列表可合并 Notebook，get 只查自身存储 | 截图详情必须走 [NotebookProvider](../../system/notebook/src/org/agentos/notebook/NotebookProvider.java#L149-L180) 的真实入口 |

### 3.2 运行结构与唯一写入者

```text
用户在已注册表面选择对象               端上 Agent / ADB
        │                                   │
签名 Agent Gateway                      content call
        └────────── 固定动作白名单 ──────────┘
                            │
              HaiproControl → LiveOsFamilies
                            │
         LiveCapabilityActions  校验、去重、解析、计划
              │              │                │
     Task / Screenshot   能力当前版本与历史    组合执行器与投递记录
      真实来源只读映射          │                │
              └────── 版本化投影与变更通知 ──────┘
                     │                     │
           固定宿主 + GenUI         Fusion 规则 + SystemUI 岛
                     └──── 指定目标回执 ────┘
```

| 数据 | 唯一写入者 | LiveOS 可以做的事 |
|---|---|---|
| 本机任务、委派运行、截图 | TaskBroker 与运行时、委派管理器、Notebook 各自负责 | 引用、订阅和按已有 API 读写。禁止反向改任务完成状态来凑组 |
| 能力定义与激活关系 | 新增 Broker `LiveCapabilityStore` | 按 Android 用户和原工作范围保存定义、绑定及当前根。运行时只读投影 |
| 组合执行及比较结果 | PR8 组合执行器 | 按组和执行代次写结果、去重及待投递记录，保留来源摘要。与定义历史分开 |
| 全局策略和源码 | `LivePolicyBus`、`OnDeviceHotPatchService`、`LiveUiHistory` | 调用其正式入口。单次组合只加任务级展示条件，不覆盖整张系统策略表 |
| 界面临时状态 | 当前宿主及 StateCells | 保存选区、稳定锚点、未发内容引用。持久事实不靠 React 内存或屏幕快照 |
| 场景数据 | `LiveDataActions` 管理 Broker 主题，应用独立管理本地主题 | 只广播必要投影或失效信号。不把任务原文、权限或版本账本塞进主题 |

**更新选路从小到大**。值变化 → 订阅推送。已支持的样式和节点 → GenUI 差分。条件和已注册动作 → 声明式计划或既有策略端口。新 TSX 函数 → 现有 `liveui/apply`、签名、热槽和单 Host 重载。新的原生操作 → 编译宿主，按原渠道发布。计划须返回 `route`、`reason`、`affectedTargets`、`requiresReload` 和可撤销范围。小改动失败时保留旧版，禁止悄悄切到重载或更高权限的路径。

**性能工作取舍**。前一轮 Mac/JVM 差异发现实验中，350 个候选文件、120 对样本，已知单文件修改时 p50 约 14.01 → 0.070 ms。预建索引和单写者是前提，省下约 14 ms。优先让常见行为绕开编译与全局重挂。源码全扫、重复散列和 Mac 固定等待保留为独立测量项，本轮不把额外重写编译器塞进交互 PR。

## 4. 跨 PR 必须冻结的契约

### 4.1 身份、版本与计划

建议 PR1 新增 `spec/live-capability/{envelope,manifest,receipt,decision-trace}.schema.json` 和 `fixtures/`。JSON 字段名与下列示例为拟议 v1。PR2 起用同一批正反例检查 Java、Kotlin 与 TypeScript 的读写一致性。未知主版本拒绝写入并保留旧版，可选字段向前兼容。

| 名称 | 生命周期与用途 |
|---|---|
| `objectRef` | Broker 生成的不透明引用。内部绑定用户、原权限域、类型、来源和源 ID。每次使用重新授权，不是凭据 |
| `runRef` | 一次实际运行，包含来源、节点、线程、turn、carrier 与执行代次。没有把握时返回候选或不可用，拒绝猜测最新一次 |
| `capId / revId` | 可以独立开关的逻辑能力及其不可变修订。修订对规范化内容、父修订和 ABI 取摘要。实例数据不进入可分享定义 |
| `rootRev / expectedRootRev` | 每个权限域的当前激活图及写前条件。旧版本写入报冲突。撤销也生成新根，不能把全局 HEAD 向后拨 |
| `requestId / operationId` | 客户端幂等键与 Broker 持久操作号。同一权限域和键、同一规范化意图返回原回执。相同键换内容拒绝。超时先查操作号 |
| `bindingId / groupId / generation` | 实际对象绑定、组合实例与单调代次。每次修改提升绑定代次，晚到模型结果与旧按钮不能写回 |
| `boot / seq` | 同一生产者启动周期内的有序事件。换 boot 或跳号先取全量，重复或倒退不应用。不同生产者的序号不能比较 |
| `surfaceId / mountEpoch / renderRev` | 物理可见区域、挂载代次、该区域的呈现版本。与内容修订、GenUI 自身帧版本、热包 buildId 独立 |
| `buildId / launchAt / baseBuildId` | 仅整包路径使用。要与当前槽、装载代次和基线一起核对。业务对象版本不能替代包版本 |

下面是一份 PR8 可执行定义的目标样例。`task.compare` 为构建后选择的能力名。安装时不绑定具体用户数据，运行实例另外带两个已解析的 `runRef`。

```json
{
  "schema": "haipro.live-capability/1",
  "capId": "task.compare",
  "abi": 1,
  "targets": {"type": "task", "arity": 2, "distinctRuns": true},
  "requires": ["task.terminal.v1", "task.result.v1", "task.region.v1"],
  "dependsOn": [],
  "writeSet": ["task.region.compare", "group.completion"],
  "steps": [
    {"id": "wait", "kind": "allTerminal", "inputs": ["left", "right"]},
    {"id": "diff", "kind": "compareClaims", "after": ["wait"], "coverage": "full"},
    {"id": "view", "kind": "project", "after": ["diff"], "show": "differences", "equal": "oneLine"}
  ],
  "notify": {"memberDone": "defer", "needs": "inherit", "failed": "inherit", "groupDone": "once"}
}
```

只允许发现接口中声明的类型、动作与算子。检查输入输出类型、目标数量、依赖环、深度、资源上限、ABI 和写集合冲突。解释器只执行有界状态转换与受控调用，不执行定义中夹带的 JS、任意路径或 shell。新增任意代码仍可走原有完整代码流程，保留现有 Agent 权限。UI 首版支持逐步组合、改参数和预览，Agent 也可直接提交相同定义。

**两种修改分开**。`scope=instance` 仅修改这组绑定的参数或局部修订，`scope=type` 为兼容对象提供动作，已开启的实例固定到自己的修订，除非显式选择一起升级。类型能力撤销时列出受影响实例。绑定代次每次修改都提升，计算键只由计算步骤、输入及其摘要确定。仅改变显示范围时重绘已有结果，改变计算规则才失效旧计算。任何情况下都不重新发起原始任务。

### 4.2 两个入口，一个 Broker 实现

- **Agent** 使用 `content://org.agentos.assistant.open-access` 的 `livecap/<method>`。`AgentOpenAccessPolicy` 已能转发合规 family，`HaiproControl.ACTIONS` 仍要求 `LiveOsFamilies.ACTIONS` 注册。保留标准系统 UID 与既有可信调用边界。
- **GUI** 在 `J/native/agent.ts` 增加 `callAgent('livecap', {operation,args})`。A 端按 [AgentGatewayProtocol.fusionExchange](../../system/assistant/src/org/agentos/assistant/AgentGatewayProtocol.kt#L104-L122) 的模式单列白名单，通过 [AgentGatewayProvider](../../system/assistant/src/org/agentos/assistant/AgentGatewayProvider.kt#L116-L142) 的包、签名与 owner 校验，转换为固定 Broker 调用。禁止请求覆盖 `op`、`action`、主体或用户。两入口都要传递经验证的调用域，不能把中间服务 UID 当成原始调用者。
- **身份传递**。现有开放入口和 Gateway 主要重建 op/action，[HaiproControl.control](../../system/assistant/broker/org/agentos/lab/HaiproControl.java#L643-L657) 还会去掉部分上下文字段，不会自动把 Binder 原始身份传到能力服务。PR1 定义受信调用上下文，开放入口在清除 Binder 身份前读取 caller UID、Android 用户、原始调用范围与会话归属，并拒绝请求伪造的保留字段。经受信 NativeClient → NativeBridge 把上下文与业务参数分开传递，在服务端核对受信来源，PR2 对 Gateway 做同样接线。不能证明来源时仅返回允许的公开诊断，拒绝读取个人回执及写操作。直接 shell/root 路径用已有真实凭据及用户映射，未绑定会话时不得从输入自封角色。
- **权限**。当前 [AppPermissionCatalog](../../system/assistant/src/org/agentos/assistant/AppPermissionCatalog.java#L93-L104) 对 `taku.root` 有特定主体限制。不能通过给整个 TakuAgent 开 root、放宽所有转发族或相信 caller JSON 来解决。平台签名系统组件按工程约定走受验证的系统入口。普通应用遵守 `content://org.agentos.assistant.permissions` 和默认拒绝，新公开读操作如需对外开放须有明确映射。沿用系统改写操作 trusted-only 边界。主用户以外未接入时明确返回不支持，绝不串读。
- **权限在使用时重验**。预览也校验所有源对象、会话与工作域，切用户、解绑、删除或撤权立即废弃缓存、动作和订阅。原始内容从权威源按需读取，日志只留代次、哈希、枚举和错误。网关沿用 48,000 字符请求约束，体积大的结果分页或引用读取。开放入口的大结果继续按 `resultUri` 规则处理。
- **入口一致性**。能在 GUI 做出的修改、试算、应用、回退、组合、草稿与查询都要有等价标准命令。宿主内部的可见性证明使用受信宿主通道，不能让任意客户端替目标出具成功证明。预装说明包含新旧版本响应、参数范围、失败码和不可用上游。

### 4.3 新接口分工和失败语义

下表省略公共的 `schema`、`requestId` 和调用身份。变更定义必须带 `expectedRootRev`，运行中改变实例必须带 `expectedGeneration`。读取返回游标和实际版本。对已注册但尚未具备实现的操作，`describe` 返回 `available=false`，调用返回 `LIVE_CAP_NOT_READY`。下表不会自动改变设备已有 API。

| 操作后缀 | 关键输入 | 主要输出 | 首个实现 |
|---|---|---|---|
| `describe`、`status`、`receipt` | 可选对象类型，或 `operationId` / `requestId` | 支持版本、宿主、操作、有效版本、分目标回执和原因 | PR1 |
| `resolve`、`list`、`get` | `type`、来源选择器、`objectRef`、分页游标 | 绑定候选、可用动作、缺失原因、来源版本 | PR2 |
| `plan`、`apply` | 定义或带基准的编辑，`scope`、目标，随后传 `planId` 和 `planDigest` | 影响面、路由、冲突、有效期、`operationId` | PR2，PR6 接用户入口 |
| `invoke`、`state` | `capId`、`revId`、目标和参数，或 `bindingId` | 实例、状态、有效输入版本与结果引用 | PR2，PR8 加组合 |
| `snapshot`、`changes` | 目标与 `boot/seq` 游标 | 可呈现的局部数据、变动键或 `resyncRequired` | PR2，PR3 接订阅 |
| `inspect`、`preview` | 目标、冻结版本、候选摘要、可选 `traceId` | 命中条件、前后差异、无法预测部分与无副作用预览 | PR5 提供内核，PR6 绑定 |
| `disable`、`enable` | `capId`、作用域与预期根 | 单项启停，后续加依赖检查与恢复 | PR2，PR7 扩展 |
| `history`、`diff`、`undo` | `capId`、范围、预期根、目标修订 | 依赖影响、冲突或指向新根的回执 | PR7 |
| `export`、`import-preview` | `capId` 或可移植定义 | 脱敏定义、依赖、兼容检查，导入后另走 plan/apply | PR7 |
| `group/get`、`group/retry`、`group/stop` | `groupId`，写操作另带预期代次 | 成员覆盖率、比较结果或停止组协调的回执 | PR8 |

`planId` 绑定主体、授权范围、规范化定义、目标与根版本。提交前重验，过期或事实已变返回 `PLAN_STALE`。`requestId` 重放先校验相同主体和请求哈希，再返回既有结果，避免成功重试被判成版本冲突。介质不可写时返回 `STORE_UNAVAILABLE`，不提前更新内存。操作者切换导致的拒绝不泄露其他用户对象是否存在。

错误处理至少覆盖 `OBJECT_AMBIGUOUS`、`SOURCE_UNAVAILABLE`、`SOURCE_EXPIRED`、`SAME_RUN`、`RESULT_INCOMPLETE`、`UNSUPPORTED_HOST`、`UNSUPPORTED_OPERATOR`、`REV_CONFLICT`、`IDEMPOTENCY_CONFLICT`、`DEPENDENCY_CONFLICT`、`WRITE_CONFLICT`、`STALE_TARGET` 与 `BASE_INCOMPATIBLE`。参数错误不重试，版本冲突重新读取并规划，缺失来源提供原任务入口，已提交后超时只能查回执。

### 4.4 回执、并发与故障恢复

**分开记录四个事实**。意图版本 `desired`、实际正在运行的 `effective`、各目标确认看到的 `presented`、最近可恢复的 `lastHealthy`。审计的 HEAD 可以指向失败记录。源码历史可以保存未生效草稿。二者都不能替代有效版本。

```text
收到意图 → 验证 → 记录待办 → 准备资源 → 发布候选 → 等待确认
                                  │             ├─ 版本确认 → 目标验证 → 健康
                                  │             ├─ 暂未确认 → 保留待办并对账
                                  └─────────────┴─ 拒绝或回滚 → 补偿 → 已恢复或部分恢复
```

```json
{
  "schema": "haipro.live-receipt/1",
  "operationId": "op-17",
  "requestId": "req-17",
  "route": "genui",
  "activation": "committed",
  "desired": "r18",
  "effective": "r18",
  "lastHealthy": "r17",
  "targets": [
    {"surfaceId": "task/detail", "mountEpoch": 9, "renderRev": 34,
     "expected": "r18", "visibility": "visible", "evidence": "frame_callback",
     "presented": null, "interactive": "unverified"}
  ],
  "acceptance": "pending",
  "reason": "TARGET_UNVERIFIED"
}
```

例中版本已提交，目标仍缺实际展示证据。`activation` 可为 `pending / committed / rejected / rolled_back / partial / unknown`。`acceptance` 可为 `pending / passed / failed / not_applicable`。只有需要呈现的目标都得到相符的证据才可报告相应级别的通过。离屏回执为 `deferred`，首开独立核验。被更高优先级的岛占用记 `suppressed`，不抢占。运行时记录 host 绑定、完成绘制与交互回送。实验室用真实上屏交叉验证，线上没有可归因的 present 时保持 `presented=null`，不得暗改成零。无 UI 的操作以权威结果回读判定。

1. **写前**。每个用户域串行比较根版本并记录持久意图、旧根、目标摘要、执行代次和必需参与者。拒绝同一输出槽的并发写入。锁内只做本地状态转换，不等待宿主、模型或网络。
2. **发布**。准备后再次检查权限与代次。先写内容，再原子更新单一根引用，执行必要的文件和目录同步。发送带代次的失效信号。局部路径使用一个已验证快照。跨进程沿用旧完整快照直到新版本完整，不承诺跨进程同帧。
3. **确认**。以 operationId、版本摘要、宿主代次及目标身份比对回执。迟到结果留审计、不能跨代覆盖。确认超时只转待决，不重发业务动作。等候中允许新草稿和不相交的只读查询。需要覆盖待决时先明确取消并提升代次。
4. **恢复**。冷启动按原生救援与 clean 标记、已持久操作、热槽与宿主实际态、活动根、订阅的次序处理。检查点损毁时使用上一个已校验根或空能力集。只重建投影、去重键和本地可重试投递。未知的非幂等外部结果停止并要求核实。
5. **补偿**。按已确认步骤的逆序补偿，只改本事务拥有且版本仍匹配的资源。失败保留 `partial` 与逐项原因，提供定向修复。`evolve/clean` 仅作明确的原生救援，不当作日常撤销。

## 5. 八份可直接分派的 PR 说明

各 PR 的「验收」均为待执行条件。第 8 节给出可复用测试套件名与命令。新增测试名是本方案建议落盘的测试，不能只在本地 out 目录留探针。

### PR1　校正提交回执，保证场景一次生效

**分支** `feat/live-next-receipts`。无前置。**主责** Broker。**并行子工作** 补丁回执与场景事务分别开发，共享 schema 和恢复样本先冻结。本 PR 不新增面向用户的可编辑功能。

**实现顺序**

1. B 下 `LiveOsFamilies.java` 一次注册 `livecap/`、操作全集与明确的不可用返回。`LiveCapabilityActions.java` 负责短构造和延迟初始化。`status/receipt/describe` 先可用。增加运行时与目标两级回执协议、持久操作号、同请求去重及按版本查询。`EvolveLedger.journal` 为尽力记录，不能充当待决事务日志。
2. B 下 `HotInboxDelivery.observe` 先核对请求身份再消费拒绝。上游拒绝无可信 buildId 时，以本次投递代次或 manifest 摘要关联，无法确认就等待对账。`OnDeviceHotPatchService` 在同锁内一次返回有效 base、build、模块及摘要，明确区分 candidate 和 committed。保留旧接口，给账本增加明确的有效快照读。禁止拼接多次 `status` 与 `module/get` 的不同代数据。
3. B 下 `EvolveLane.java`、`EvolveMaterializer.java`、`EvolveActions.java`、`EvolveReconciler.java` 统一分类。去掉缺字段时默认为 committed 的分支。补丁 pending 时暂停后续车道并保存恢复游标，拒收或晚回滚按真实态补偿。策略 put、reset 的 delivered 或 timeout 同样不能充当 applied。重启时以槽、隔离名单及对应 seq 与 digest 的宿主 ACK 对账，阻止候选态被自动采为当前态。沿用原来跨车道顺序应用、失败逆序补偿和尽力 undo 的不同语义。
4. `LiveUiActions.java`、`LiveUiHistory.java` 保留个人源码 head 和未提交草稿，另报 `effectiveRev / pendingRev`。晚回执不能覆盖其后新写入的工作区。K 下 `hotbundle/HotBundleRuntime.kt` 提供最终提交或回滚事件，保留原心跳。核对 `HotBundleSlotManager.kt` 的 1,500 ms 试用期限、30 s 早夭窗口和 10 s 两次故障熔断，修订仍写 3 s 的规范、预装说明和夹具，保留旧基线数据的历史标签。本 PR 不调整实际阈值。
5. B 下 `LiveDataActions.java` 新增内部批量事务。复制候选、处理过期、统一校验、一次落盘、提升一次 seq、一次投递。`LiveMorphActions.java` 的 trigger 和 clear 都使用它。失败不改变内存、磁盘、active 和信号。持久化成功但通知失败记 `deliveryPending`，重启也补投空快照。以同一份场景记录恢复 active，日程与冷却数据可独立保存。`sceneId + generation` 保护迟到清退，终止只删本场景拥有的键。
6. K 下 `liveshell/data/LiveDataBus.kt`、`LiveDataBridgeModule.kt` 与 J 下 `liveshell/liveDataStore.ts` 统一合并容量与 TTL。先保留有效 Broker 主题，再对剩余本地键确定性限额，持久本地键不静默删除。管理中的 `morph.*` 禁止被本地同名值覆盖。保留 Live Lab 并显式标明本机兜底。岛发出、已接收、实际呈现分别记账。

**验收**。套件 B1、J、K。将既有主机反例转成强断言。0、62 个无关主题时一次只见一个完整快照。63、64 个且两键均不存在时返回 `LIVE_MORPH_DATA_FAILED / TOO_MANY_TOPICS`，重开无孤儿键。另验原键覆盖、单键已存在、clear 落盘失败、旧 clear 晚到、进程在 rename 后死亡。注入 committed、pending、rejected、rolled_back、缺结果与过期拒收，只有当前操作的真实 committed 能推进有效指针。屏幕关闭后唤醒、Broker 重启、晚回滚和原生 clean 都要复测。设备验证四类毒包与旧客户端兼容。

**回退与交接**。新增记录用版本化旁路存储，未决未核销时禁止回落为成功。只读旧格式并核对原槽，必要时使用原救援，不删除活动工作区。交付 `receipt-v1`、`scene-batch`、`notch-decision`、`task-identity` 四组固定夹具，后续分支不依赖 PR1 的本机数据。

### PR2　注册任务对象，给已有任务附加动作

**分支** `feat/live-next-objects`。前置 PR1。**主责** Broker 与签名 Gateway。与 PR5 并行。

**实现顺序**

1. B 新增 `LiveObjectResolver`、`TaskObjectAdapter`、`LiveCapabilityStore`、`CapabilityPlanner`。复用 `FusionTaskActions` 的状态来源和 `TaskBroker` 原任务目录。按 `owner + phone + brokerTaskId` 或 `owner + delegate + nodeId + taskId` 形成对象键。运行键补上 runtime、线程、回合及 carrier。来源 event 转 phone task 时保留对象身份。导入会话缺少可验证运行标识时只读。
2. 为 J 下 `model/projects.ts`、`hooks/taskRunFeed.ts` 和 `hooks/useTaskRun.ts` 提供显式解析接口。用原请求、`runtime-info.json` 与受信委派记录校准。传入 threadId 存在多个候选时展示时间、来源和回合供选择，不自动拿最新回合。首次还未分配 turn 时保持等待，在绑定前校验请求没有被替换。支持枚举历史任务时分页查权威索引。Fusion 近期列表最多 64 项，结束后约 6 小时可消失，不能用缺席推导完成。
3. 持久化不可变定义与当前根，支持单能力注册、停用和原子比较写。最小算子限定为字段读取、条件、投影、调用已注册的本地动作。用「显示已运行时长并打开原任务」作小样本，存量任务与新任务共享定义。无可用宿主仍可通过 Agent 查定义与结果。PR7 增加多版本、依赖、选择性撤销和导出。
4. 兑现 4.2 的 `livecap` Gateway 白名单和同源 `content` 路由。B 的下游适配器 保留真实用户域、会话和工具许可。J 增加类型化客户端，K 的原生桥若有 action 限制同步登记。PR2 另在 K 的 `livelab/LiveLabActivity.kt` 提供经新签名 Gateway 读取的只读诊断行，显示能力版本与解析来源。读失败不走本地假成功路径。PR2 一次给 `chat/TaskRunSheet.tsx` 留 `TaskCapabilityRegion`、`useTaskContinuity`，给 `AllTasksSheet.tsx` 留 `EditTargetMenu`，`components/AgentChatScreen.tsx` 只传已解析引用与回调，默认空实现不改变 UI。PR2 冻结 `canSwap(target, writeSet)`，默认有输入争用即推迟。PR3 消费，PR4 提供真实状态和放行事件。
5. 提供 `snapshot/changes` 带版本的对象投影。可复用 Fusion 的文件变更通知做唤醒，但能力读模型必须独立分页并回到 Broker 取值。注册时先订阅再取带序号快照，缓存并合并后续消息。通知只带变更键和版本，应用不可见即降频，掉事件通过校验和重取恢复。

**验收**。套件 B2、J、K。新增 `TaskObjectResolverTest`、`CapabilityRegistryTest` 和网关正反例。跨用户、同标题、同线程多 turn、同任务重试、共享 carrier、空来源、超过近期窗口、重复请求、传入伪造权限域和旧根竞争。并发两个写入同根恰有一个成功。相同请求重复 100 次只有一个 operationId。旧 App 对未知操作可降级。隔离 AVD 上从 Agent 安装最小动作，重开 GUI 与 Agent 读同一版本，再从签名测试客户端执行，未获权普通应用不能读写。完整 GUI 编辑入口留到 PR6。

**回退与交接**。能力读取失败只隐藏扩展区域，原列表、追问、停止、打开任务全部保持。空根等价于未安装能力。交付稳定对象引用、当前根接口、局部挂载空实现、动作清单、事件流与只读测试源，供 PR3/4/7 同时启动。

### PR3　让真实任务区域局部更新

**分支** `feat/live-next-task-region`。前置 PR2。**主责** Agent App 渲染。与 PR4、PR7 并行，使用 PR2 提供的稳定边界，禁止改编辑器所有权。

**实现顺序**

1. 在 PR2 的 `J/chat/TaskCapabilityRegion.tsx` 中只挂一个活动任务区域，位置在详情滚动区内，输入栏之外。`AllTasksSheet` 用轻量摘要，避免每行持有原生 store。保留原记录、等待态、错误态和停止操作。目标不可用显示原因和原任务入口。
2. 新增 `taskProjection.ts` 将已验证声明和权威数据映射为 [GenUI 现有协议](../genui-ast.md)，沿用 J 下 `genui/GenUiSurface.tsx`、`genuiAstCompiler.ts` 与 `genuiAstPatch.ts`。属性变化用 PATCH_PROPS，增删和排序只触及对应节点。按钮只允许调用运行时声明过的动作，校验节点、绑定版本及允许参数。现有十种原语没有输入框，中文编辑器必须留在稳定宿主。
3. K 下 `TakuAgentModule.kt`、`genui/GenUiSurfaces.kt`、`GenUiAstStore.kt` 和 J 的桥成对增加受管区域的 `acquire / commit / reset / release`，按钮事件也回传绑定、挂载代次和呈现修订。旧版无凭据写入和 reset 不得影响受管区域。新增单写者凭据与 `mountEpoch`，在当前存储的同步边界同时验代次、修订和 base。JS 和原生直达互斥机制不能阻止两个 JS 写者。整树快照也须验代次，不能因忽略 base 倒退。当前代的增量遇到 `STALE_BASE` 最多拉一次权威全量。旧代回调、卸载后的事件和旧按钮全部拒绝。
4. 首版使用经签名应用内的 JS 构树 → `genuiAstCommitBytes` 路径。Broker 只给类型化数据，不把外部二进制塞入 JS 免签入口。`GenUiDirectIngress` 可作为后续测量选项，必须使用独立 GenUI 信任锚和现有签名校验。无信任或 `WRONG_ORIGIN` 时保留旧投影，禁止降低校验。
5. 新增挂载回执，至少区分 `stored / bound / drawn / actionReady / error`，写入 PR1 目标记录。单个原生 store 提交后仍可能未挂载。复用当前 64 个 surface 上限、256 KiB 帧、4,096 节点、深度 32 的边界测试。超限优先分页、折叠，失败时不替换旧树。每次事件只刷新订阅者，不能依赖 `hooks/taskRunFeed.ts` 两秒轮询作为实时通道。

**验收**。套件 J、K、B2。新增 `TaskProjectionTest` 与 `GenUiLeaseTest`。同一真实任务上改一个值、插入一个按钮、改顺序及删除，断言目标节点变化、无关节点身份不变、JS runtime 代次不变、`host.reload` 计数为零。旧整树迟到、刚切任务就点旧按钮、进程重启、store 被淘汰、掉序号、损坏帧均不串任务。实机按第 7 节测正确画面和首次操作。

**回退与交接**。区域级禁用或单个渲染异常只退回最后完整投影或原任务详情。无原生模块时给出 `UNSUPPORTED_HOST`，不以空白或错误卡报成功。输出局部挂载协议、渲染时序与埋点，PR6 接入真实编辑预览。

### PR4　稳定交互边界与状态迁移

**分支** `feat/live-next-continuity`。前置 PR2。**主责** 输入、状态与音频。与 PR3 平行，以 PR2 空区域和可控子树变化独立验证。PR6 再验证真实双路径。

**实现顺序**

1. J 下 `state/restoreContract.ts`、`state/stateHandles.ts`、`state/useChatStateCells.ts`、`chat/chatHotCutKeeper.ts` 与新增 `useTaskContinuity` 管理当前任务运行引用、展开的 block ID、首个可见 block 与像素偏移、选区、焦点意图、草稿修订和待确认命令。按用户、会话、运行分键。大文本沿用原草稿存储或带大小约束的独立草稿，StateCells 只存引用与版本。不得用普通聊天草稿覆盖任务追问草稿。
2. 同步 `spec/live-state/cells.json`、夹具、对应 Java 和 TS 编解码及迁移。K 下 `liveos/state/StateInstaller.kt`、`TrialWatch.kt` 继续执行试用写保护。旧版本未知字段跳过并记录，不把读取失败写回为空。状态恢复顺序为用户与会话 → 当前任务与活动回合 → 路由与面板 → 记录快照 → 滚动锚点 → 草稿、选区和焦点 → 订阅续接。水位只用于检测倒退，不替代缺失的初始快照。
3. **局部替换**。当前 TextInput、输入连接和正在拖动的原生视图保持实例。变更按读写集合分为无关区域立即更新、命中当前对象等本次交互结束、影响整个运行时等待全局安全点。冻结拖动的 ID 和命中几何，重新布局前补偿滚动位置。不得在按压期间悄悄改变抬手动作。
4. **整包替换**。J 下 `native/hotCut.ts` 的 `beginGesture()` 必须接入真实业务。DOWN 建立令牌，UP、CANCEL、失焦、卸载恰好释放。中文组合态由原生编辑状态确认，单靠 JS focus 不足。无法确定时保守等到结束编辑。K 下 `hotbundle/HotCutAnimationBarrier.kt` 和 `HotBundleRuntime.kt` 在切包前再确认一次，超时明确 `BUSY_INPUT` 或 `deferred`，不强行打断。整包切换仍执行原动画清理、单 Host reload 与恢复。若未来要求重载中仍能键入，需独立于 React 树的原生编辑宿主，首版不作此承诺。
5. **语音与命令**。`HotBundleLifecycle.kt` 的 scheduled 是异步受理。K 端以 PR1 的最终 commit / rollback 事件和启动代次结算 H 下 `assistant/AudioIoShim.kt`。旧版失败时保持原交接时限和资源释放。J 下 `native/voiceHotCut.ts` 不把 scheduled 当最终成功。已发出的 steer、stop、answer 按已有 requestId 或可核验的业务标识回读。没有幂等保证的命令在未知状态绝不自动再发。

**验收**。套件 S、J、K。新增 `TaskContinuityTest`、`CompositionBarrierTest`。测试中文拼音未定字、选区替换、横滑中取消、两指中断、焦点切换、长列表、跨任务切回、流式追加、语音切换、前后台、杀进程与旧版回滚。局部更新时输入连接、手势所有者和当前任务不变。定字只出现一次，光标位置正确，同一有效锚点恢复误差建议 ≤2 dp。整包繁忙必须延迟。恢复后可继续操作，已提交命令不重复，音频报告真实间断和重复，不能只验会话 ID。

**回退与交接**。关闭新迁移读写前保留旧草稿与最后已知兼容快照。未确认输入保留在旧宿主，明确显示等待原因。向 PR6 交付 `canSwap(target,writeSet)`、`capture/restore`、延迟原因和状态差异断言。

### PR5　决策记录、反事实回放与双入口提醒

**分支** `feat/live-next-decision-replay`。前置 PR1。**主责** 策略内核与 Home。可与 PR2 同步开发，只消费 PR1 的纯数据夹具，不引用尚未合并的对象服务。

**实现顺序**

1. P 下 `DecisionTable.java` 把首条命中求值提取为单一实现。原 `decide` 和新增 `decideWithTrace` 同源。无跟踪路径不构造逐行记录。记录实际使用的端口、ABI、seq、digest、命中行或 default、必要枚举与布尔输入、输出和来源标记。仅保留明确允许的字段，环形有界存储，禁止存通知正文、语音和凭据。
2. H 下 `fusion/notch/FusionNotchController.kt`、`FusionNotchReducer.kt` 在一次 reduce 和其派生 render 中固定策略表、参数、成员映射快照和同一时钟值。记录真实计算与为判断 UI 而发起的合成查询，两者分开。`cardOpen` 目前合并了其他卡与 userBusy。若需区分正在输入，新增明确来源和未知值，不能从 cardOpen 猜用户在打字。
3. P 增加 `DecisionReplay`，B 端扩展 `LivePolicyBus.replay` 与 `LivePolicyActions`，让 `policy/trace` 和 `policy/replay` 按 kind 分发。保留现有 FSM 协议及旧样本。decision 将相同输入分别交给原表和候选表。按实际 digest 找原表，缺 digest 或日志覆盖明确报 `TRACE_INCOMPLETE`。不能用最新表冒充历史，也不能把第一次分歧后的固定输入视为真实未来。params 只做值差异，不伪装成决策回放。
4. H 下 `fusion/notch/NotchPart.kt` 与 `assistant/AssistantSession.kt` 把「岛该显示什么」和「旧回复卡是否可以展开」分开。当前 `H/fusion/core/FusionSeams.kt` 的 `RevealGate` 只传 threadId 与两个布尔值。扩展签名，接 `H/assistant/IslandHandoff.kt` 的 taskId、turnId 与新绑定代次。若无法证明同一回合，保留原单任务规则。新增按运行身份查询的 `groupDisposition`，只有精确命中且已持久登记的组合普通成功才暂缓两个入口。缺身份、过期映射、组服务不可用，沿用原有提醒。`needs`、确认、登录、失败和停止保留原所有者及展示优先级。锁屏、沉浸、用户在对话中、预算用尽继续遵守原策略。
5. 组行为属于实例覆盖，使用局部纯决策，不能写全局 `fusion.notch.admission` 来静音某两项任务。影子回放不运行 `Effect`、不消耗预算、不写已读、不调用 answer。只有正式展示才能按业务键入账。同步主机 CLI、预装 `references/policy.md`。修改被嵌入的内核源时，核对 [C1 补丁范围](status/C1.md)，用 `system/island/update-patch.py`、`image/recents/update-patch.py` 等对应生成器保持镜像一致。

**验收**。套件 P、B2、K。新增 `DecisionReplayTest`、`NotchGroupRoutingTest`。无候选变化时所有决策等价，同一次 reduce 期间热换表不得混读。PR5 用可控成员映射与真实 reducer 验证「普通成功只收件、需要决定照常、失败照常、旧卡不复活」，真机验证非组任务不退化，真实组服务在 PR8 验收，交叉覆盖锁屏、已有卡、预算为零、同线程不同回合、旧组解除、合成查询、未知输入和 trace 环覆盖。回放前后通知数、预算、回答数必须完全相同。未改行为的宿主输出与旧版一致。

**回退与交接**。关闭记录器不影响原 `decide`，读取旧表始终可用。禁用组覆盖后原路处理新的事件，不重放旧提醒。输出已脱敏的决策样本、策略摘要约束、组展示协议与可解释的命中记录。

### PR6　让用户从目标本身进入「修改这里」

**分支** `feat/live-next-edit-here`。前置 PR3、PR4、PR5、PR7。**主责** 产品交互与端上 Agent。PR6 是第一条面向用户的完整编辑路径。PR7 未合入时只可联调预览。

**实现顺序**

1. J 新增 `EditTargetMenu`、`LiveEditSheet`、目标注册器与客户端。先在 `AllTasksSheet` 的可见操作、`TaskRunSheet` 的区域菜单和任务卡详情放入口，复用现有间距、字号、明暗主题、中文和英文文案及返回键行为。所有操作支持无障碍。`TopTaskStrip` 只显示活跃任务，不能作为唯一入口。不得为修改功能重新启用已撤下的 Feed、Panel 和第二个岛。
2. 固定五步交互。选中目标与当前版本 → 改显示、加动作或改规则 → 用同一来源的当前数据预览影响与限制 → 选择临时试用或保留 → 一键撤销。每一步都能退出。只预览时不得持久化业务动作。用户明确要求直接应用时走同一校验，不增加额外审批环。
3. 目标由宿主主动注册 `objectRef / surfaceId / mountEpoch / editableSlots / supportedOps`。长按与无障碍动作传对象引用，不依赖屏幕 OCR 猜来源。陈旧选中、页面切换、离开作用域返回 `STALE_TARGET`。侧键只在能提供可靠目标的表面复用已有 Fusion 调用。其他应用明确显示「当前页面没有可修改目标」并给出原操作。
4. 请求解释时显示 PR5 实际命中的字段、作用范围与反例。自然语言由已有 Agent 回合生成候选定义，通过 PR2 验证。没有模型或离线时仍能用结构化选择器修改已支持项。本地模板不能充当生成成功。无法映射到现有能力的请求说明需要修改源码或宿主。源码分支独立显示其回退范围，不冒充可独立撤销。
5. 预览绑定基准版本、输入摘要和活动目标。预览期间新事件到达只更新临时展示，提交必须复核影响。试用建议为本次对象或限定次数，到期后撤掉覆盖而不触碰原事实。保留把临时定义提升成正式修订，不能把第一次执行的副作用重做一遍。
6. GUI、Agent 分别调用 `inspect / preview / plan / apply / receipt / undo`。正确展示等待输入、已保存尚未显示、已生效、回退中、失败原因与重试入口。把上述例子、权限错误和方法加进预装技能及中英用户说明。

**验收**。套件 B2、J、K、P 及 PR7 的历史用例。两条交叉路径必须都通。先由 GUI 修改一个真实 Task 的显示，Agent 回读相同 rev、来源与效果并撤销。再由 Agent 修改提示条件，GUI 给出原因、切换范围和撤销。切换任务后点击旧菜单、重复确认、忙时关闭预览、断开模型、文字放大、浅深色、返回键、TalkBack 和屏幕旋转全部验证。对照一次实际规则回放，手动判断与命中行一致。

**回退与交接**。按目标类型关闭编辑入口，原任务和最近健康定义仍可读。损坏预览只销毁临时状态。进入 PR8 前交付可以配置显示、规则、范围、试用和单项撤销的真实交互录像与 Agent 回读。

### PR7　独立能力历史和按项撤销

**分支** `feat/live-next-capability-history`。前置 PR2、PR5。**主责** 存储与恢复。与 PR3、PR4 并行，使用无 UI 的宿主确认夹具。先于 PR6 合并。

**架构决策**。首版让 PR2 的 `LiveCapabilityStore` 独立维护声明式能力图，B 新增 `CapabilityHistory`、`CapabilityDiff`、`CapabilityRecovery`。复用内容寻址与版本校验方法，使用单独的对象目录与垃圾回收根。`EvolveLane.ORDER` 当前只有 rules、policy、overlay、shell，[EvolveLedger](../../system/assistant/broker/org/agentos/lab/EvolveLedger.java) 的归一化、摘要和缺失检查都依赖该列表。直接在旧 state 塞入 abilities 可能被丢弃。首版不增加第五个物化写者。

| 用户意图 | 调用 | 真实边界 |
|---|---|---|
| 去掉某项能力的一个改动 | `livecap/undo` | 在最新图上生成一笔只影响该能力的新提交 |
| 临时关闭并保留定义 | `livecap/disable`、`enable` | 改绑定和订阅，保留历史。重新启用要重检 ABI 和依赖 |
| 恢复源码 | `liveui/undo`、`liveui/checkout` | 按个人源码分支恢复，可能涉及多个模块。先显示影响范围 |
| 恢复旧系统车道 | `evolve/undo` 或 `checkout` | 沿用原车道。完成后重验能力依赖，无法兼容项暂停并显式报告 |
| 紧急恢复到干净环境 | 原生救援与 `evolve/clean` | 先写持久阻断标记并停止能力发布，再执行原恢复。能力根归空，历史保留，重启不自动复活 |

**实现顺序**

1. 单独的每用户目录建议为 `<haipro>/livecap/<user>/`。`objects/` 以 SHA-256 保存规范化的不可变定义。`roots/` 保存 capId → revId、启用状态、依赖和作用域。`current` 只指向一个完整根。`operations/` 保存待决与恢复进度。`bindings/` 和 `runs/` 不参与历史 checkout。所有目录和引用限定在服务自身权限范围。先校验内容和 parent，再持久化根，最后原子切指针。
2. PR2 的 v1 根向后可读。首次升级导入旧定义并生成一笔 genesis，缺任何 blob 必须报告损坏。旧 APK 或 Broker 不认识的新主版本只读降级。升级 base 时校验 ABI、算子版本、来源和宿主槽。缺依赖给出受影响清单，禁止把旧源码路径盲目覆盖新基线。
3. **撤销算法**。读取最新根 G，找到指定作用域内能力 X 的目标父版本。以 G 为起点只替换 X 的修订或移除首次创建。对受影响的反向依赖重新校验，按拓扑重算相应区域。写集合相交且无合并规则返回 `WRITE_CONFLICT`。依赖项会断时返回 `DEPENDENCY_CONFLICT` 和阻塞清单，默认不级联删除。重新比较 G 和作用域代次后提交 G'，记录 `undoOf`。其他能力和后来修改必须保持摘要不变。
4. **恢复与回收**。启动先处理原生 clean 和未完成撤销，再接受订阅。中途中断在写入前继续用旧根，发布后依靠持久操作记录核对。坏根回退到最新可验证健康根或空集。当前、健康、待决、标签、活跃依赖及撤销所需版本作为回收根。容量不足时先回收未引用对象，再拒绝新提交，绝不破坏恢复路径。
5. **导出**。只导出类型、声明式规则、模板、版本、依赖及校验摘要，移除用户 ID、实际任务/截图引用、凭据、内容、历史与运行结果。自由文本中的私有数据无法证明已剔除时，要求删改或禁止导出该字段。导入预览只报告缺口与适配，重新选择本地绑定后才可应用。首版不做云同步和发布市场。

**验收**。套件 B1、B2、P。新增 `CapabilityHistoryTest` 与 `CapabilityRecoveryTest`。执行 A1 → B1 → A2 → C1 → 只撤 A2，期望 A1、B1、C1 同时有效。并发写同根、同槽竞争、依赖环、移除仍被引用版本、损坏对象、写满、原子切换前后杀进程、跨 base、旧 pending 遇 clean、导出隐私扫描。验证运行记录与用户草稿内容不变。还原回退后首个动作成功且历史可审计。

**回退与交接**。独立能力总开关可切空投影并阻断挂起操作，保留原 Store。旧系统恢复接口依旧可用。向 PR6 提供按能力列出的影响预览、展示范围、失败原因、回执查询和定向撤销。

### PR8　两项真实任务的组合执行与截图复用

**分支** `feat/live-next-task-composition`。前置 PR6。**主责** 产品集成。内部拆为三笔可独立评审的提交，保持一个合并单元。第一笔补任务结果来源与状态机，第二笔接提醒与真实视觉，第三笔只新增 Screenshot 适配、动作与验收样例。

**交付分界**。PR6 已支持安装配置与通用编辑。PR8 只向注册表贡献 `allTerminal / compareClaims / project` 的实现、依赖声明与绑定器，不新增一条“帮我比较”硬编码分支。预览和正式执行均编译成同一份有版本的步骤图，预览把所有产生业务效果的出口替换为收据。运行态按对象推送，不把草稿、历史版本或界面挂载状态当任务终态。

**A．结果来源**

- B 新增 `TaskResultResolver`，以受信对象索引查目录，拒绝由调用者提供路径。核验用户与工作域、请求任务 ID、线程、真实 turn、carrier、终态和内容摘要。`result.txt` 可能是聊天文本或结构化运行结果，分别解码。结合 `done` 和终态记录判定完成，不能只等文件出现。对需用户操作的阶段继续等待。不得自动确认任何问题。
- [Fusion 结果](../../system/assistant/broker/org/agentos/lab/FusionTasks.java#L26) 最多 1,200 个码点，聊天的 `state.message` 常为完成提示。委派的 `RemoteDelegateManager` 同一 taskId 可以继续多个回合，Fusion 近况只有 summary。远端必须由已授权可定位到指定回合的完整来源证明，否则降为 `summary_only`。本地源受 [TaskRetention](../../system/assistant/broker/org/agentos/lab/TaskRetention.java) 影响，过期返回 `source_expired`。故障、超时、未完成、缺内容、截断分别保留。
- 首版比较两个独立结果。相同 carrier，或同 runtime、线程和 turn 的 follower，返回 `SAME_RUN`。全文提供原文位置和摘要，默认只在本机计算。相同结构键、单位、范围与可比字段用确定性比较。自然语言可由获权模型生成带证据的候选主张，逐项校验来源、文字区间和原文摘要。模型不可用时仍允许并排阅读。不得在未获权时将原文外送。

**B．组合运行**

| 当前状态与事件 | 必须执行的转换 | 不能发生的事 |
|---|---|---|
| 创建绑定 | 固定两项 runRef 与定义版本，先订阅并记录水位，再取快照补齐创建缝隙。Home 确认成员范围与提醒策略后才启用暂缓 | 把添加组以前已展示的通知事后算作已抑制 |
| 两项工作仍在进行 | 保持 `waiting`，分别显示原进度。`needs` 跳回原来唯一入口，答复沿用已有 askId 校验 | 因一个成员完成而停止另一个，或由比较器替用户回答 |
| 正常完成一个 | 持久登记待汇总成员，任务详情立即可查。精确命中的普通完成提示暂缓 | 取消原任务，隐藏失败或确认，改全局静音 |
| 两项终态且可比 | 进入 `comparing`，以 groupId、两个 runRef、输入摘要和计算计划摘要去重，按当前代次验收结果，生成带证据结果 | 旧代迟到覆盖、两条摘要推出「一致」 |
| 失败、停止、超时、离线、缺原文 | 失败与需要处理的事项立即沿用原路。等待到期进入 `partial`，列出已收、缺失与重试入口 | 无限压住另一项结果，断线时推断已完成，自动重新运行任务 |
| 比较中变更规则 | 纯视图变更复用已算结果，语义变化提升代次并使旧计算失效。保留用户操作和原始事实 | 计算两次导致汇总通知两次 |
| 结束、撤销、重启 | 结果与待投递键同一事务写入。重启先对账再恢复。停止组仅释放组订阅和覆盖 | 删除历史答案、补发旧成员通知、恢复已过期权限 |

建议默认等待上限为首个终态后 10 分钟，可在定义中缩短。超时先展示部分结果，缺失项稍后完成只更新同一结果，不能再次自动弹出。投递使用稳定组键，版本更新替换已有结果。**同一组本次执行的自动提示最多一次**，键以 `groupId + 执行轮次 + 效果类型` 为准，不随视图或计算代次改变。无可查询回执的非幂等副作用遇未知状态不盲重试。组服务故障使未确认的临时覆盖失效，必须能回到原任务读取，不让静音永久遗留。

结果状态固定为 `equal / different / inconclusive / partial`。只有完整且可核验的比较范围全部匹配才显示「本次比较项一致」。明确差异要给出 A/B 的原文证据。语义无可验证依据、范围不齐或单位不明保留不确定。模型称一致不能单独决定折叠。输出带 `coverage`、`evidenceRefs`、`missingReasons` 与来源时间，来源被撤权后禁用回跳或按原数据要求清理派生内容。

**比较器的最小可复核样本**。测试专用输入为两份来自不同真实任务的输出，每份同时携带主张标识、值、单位、范围和可回跳的原文片段。先用夹具验证下表，再用真实执行替换夹具，比较器不读取预期标签。

| 左侧与右侧输入 | 预期 | 不得通过的捷径 |
|---|---|---|
| 同一口径的构建数量 12 与 12，范围完整 | equal，折叠一行，仍可展开来源 | 只因标题相同就折叠 |
| 前 1,200 字相同，末尾分别为 12 和 15 | different，定位末尾两个片段 | 对摘要求等 |
| 一个是排队时间，一个是总时长，数值都为 12 | inconclusive，列明口径不同 | 只比较数字 |
| 一侧失联、过期或仅有摘要 | partial，列出仍可查看的来源 | 以空值替代 |
| 两个任务 ID 指向同一 carrier | SAME_RUN，要求另选 | 伪造双来源 |

**提醒链交接**。PR8 通过版本化的成员映射提供 PR5 预留的查询。Broker 写完绑定后向 Home 发出作用域、runRef、代次、过期时间与摘要，收到 Home 对同一版的确认才提示用户「成员完成已合并」。若 A 在确认前已弹出，记录已展示事实并提示覆盖从确认起生效。组完成走现有 Fusion 呈现路径，使用稳定 groupId 和组结果详情动作。旧宿主不支持该动作时保留普通提醒和应用内收件入口。点击必须直达相应组，不能用 `livemorph` 的回 Home 操作冒充。

**C．第二对象**

B 新增 `ScreenshotObjectAdapter`，用 `NotebookBridge.provider(user,"queryEntries",…)` 分页发现、`get` 取单项，必要时通过 `reference` 授予单张原图只读引用。对象键为当前用户与 Notebook entry ID，内容版本核对 `sha256`，来源变更单独校验。仅在 `sourceResolution=linked` 且来源有效时生成带出处的可编辑引用。`pending / not_found / unavailable`、删除、切用户或不可读分别提示。默认不取整库图片、不把图片复制进历史、不自动插入第三方输入框、不发送。

首版入口在自有客户端的已授权截图选择器和引用草稿区域。通过共用注册表、GenUI、编辑入口和单项撤销，加入从截图创建引用的动作。**扩展验收**要求无需新增家族、版本系统、渲染器、全局策略或系统窗口。允许增加新的可信数据适配器。若必须复制一套主流程，PR8 先回到接口评审。

**验收**。套件全量及第 7 节所有核心用例。使用两个真实本机独立运行完成一轮相同、一轮分歧、一轮中途改规则。另测 follower、只见远程摘要、>1,200 码点且差异在末尾、一次失败、回答已过期、同一来源重复到达、进程重建。截图至少测可验证链接、来源缺失与已删除。真实任务必须由正常入口创建，`fusion/task/inject` 只作可控回归。断开开发机后，再用当前安装版本完成一次不依赖模型的新组合。

**回退**。先停新组合接入，解除组级普通完成提醒覆盖，保留现有任务和已生成结果。截图适配单独停用。必要时逐项撤能力，最末才使用原生救援。不得靠重新安装、清空数据或丢弃原任务恢复。

## 6. 一条可以端到端复验的调用链

以下为 **PR8 后预期交互**，当前 #196 没有 `livecap/*`。示例在设备 Agent 的 shell 里执行，示例 ID 要替换成上一步回读值。使用平铺参数，禁止传 `op` 或 `action`。示例中的短摘要仅用于说明字段流动，真实摘要使用完整值。GUI 通过同名 operation 和相同 args 走签名 Gateway。

```sh
D=content://org.agentos.assistant.open-access
content call --uri "$D" --method livecap/describe
content call --uri "$D" --method livecap/list --arg '{"type":"task","limit":20}'
content call --uri "$D" --method livecap/resolve --arg '{"type":"task","selector":{"source":"phone","brokerTaskId":"101"}}'
content call --uri "$D" --method livecap/resolve --arg '{"type":"task","selector":{"source":"phone","brokerTaskId":"102"}}'
```

前两项分别返回可用动作与根版本、调用者可见对象。两次解析拿到各自的 `objectRef` 与 `runRef`。在独立测试机，将第 4.1 节 JSON 写入请求的 `definition`，用 JSON 序列化工具生成 `plan.json`，至少包含 `requestId`、`scope=type`、`expectedRootRev` 和 `definition`。结果返回 `planId`、`planDigest`、`affectedTargets`、`route`、`warnings` 与有效期。下列样例只处理本地已有任务，不要求发送新消息。

```sh
content call --uri "$D" --method livecap/plan --arg "$(cat plan.json)"
content call --uri "$D" --method livecap/preview --arg '{"planId":"p1","planDigest":"sha-1","targets":["o1","o2"]}'
content call --uri "$D" --method livecap/apply --arg '{"requestId":"req-install-1","planId":"p1","planDigest":"sha-1","expectedRootRev":"r10"}'
content call --uri "$D" --method livecap/receipt --arg '{"requestId":"req-install-1"}'
content call --uri "$D" --method livecap/invoke --arg '{"requestId":"req-bind-1","capId":"task.compare","revId":"v1","targets":[{"objectRef":"o1","runRef":"run1"},{"objectRef":"o2","runRef":"run2"}]}'
content call --uri "$D" --method livecap/group/get --arg '{"groupId":"g1"}'
```

执行前逐层检查 provider 的 `ok`、业务结果及有效版本，不能仅靠 shell 退出码。`pending` 时查原 `operationId`，只有 `effective` 匹配且目标支持才继续。`invoke` 在同一请求内验证两项绑定并创建组，返回 `bindingId / groupId / generation`。若只用于本次，首个 plan 即选择实例范围，不先安装类型动作。

```sh
content call --uri "$D" --method livecap/inspect --arg '{"bindingId":"b1","traceId":"t1"}'
content call --uri "$D" --method livecap/plan --arg '{"requestId":"req-edit-plan","scope":"instance","bindingId":"b1","expectedRootRev":"r11","expectedGeneration":1,"edit":{"stepId":"view","field":"show","value":"all"}}'
content call --uri "$D" --method livecap/apply --arg '{"requestId":"req-edit-1","planId":"p2","planDigest":"sha-2","expectedRootRev":"r11","expectedGeneration":1}'
content call --uri "$D" --method livecap/history --arg '{"capId":"task.compare","scope":"instance","bindingId":"b1"}'
content call --uri "$D" --method livecap/undo --arg '{"requestId":"req-undo-1","capId":"task.compare","scope":"instance","bindingId":"b1","expectedRootRev":"r12","expectedGeneration":2,"targetRev":"v1"}'
```

**必须能解释的最后状态**。根版本继续前进，实例行为回到 v1。两条原任务的源 ID、回合、结果摘要和已提交操作数与撤销前一致。组只出现一次最终提示，另一项无关能力的修订不变。若期间有外部写入，旧预期版本应被拒绝，先重新规划。

## 7. 验收设计

### 7.1 四层证据

| 层次 | 运行方式 | 通过可以证明什么 |
|---|---|---|
| 单元、契约、故障注入 | 主机 JVM、Kotlin、Node、Python。使用同组 schema、固定输入、固定时钟、拒收和乱序夹具 | 身份、状态机、序列化、选路、回放和补偿逻辑。依赖替身不能证明设备行为 |
| 隔离模拟器 | 每项新增设置和功能按项目约定在独立硬件 GPU AVD 验证。显式序列号，普通应用、签名 UI、Agent 三种身份 | GUI 写、Agent 读与反向路径，同源版本、权限和实际界面。没有目标 ROM 宿主的项标记未覆盖 |
| Pixel 9 release | 同一 ROM、base、签名、刷新率档、负载、网络与温度窗口。冻结对照 SHA 和候选 SHA | 正确上屏、真实可用、切换连续性、资源成本、自愈与延迟分位数 |
| 发布和日用 | 独立 QA 核对原始证据，阶段启用、重启与 base 升级、连续 7 天日用观察 | 误回滚、兼容、崩溃与长期稳定性。未跑完不能称为 GA |

功能验收不能跳过隔离 AVD，性能结论按 G4 仅认 Pixel 9。装包、编译、测试、设备激活、真实功能和对外发布分别记录。本次仅交付方案，没有对个人设备或生产环境执行操作。

### 7.2 计时与性能预算

为每次操作分配关联 ID。设备内时间戳使用同一单调时钟。Mac 只在自己的时钟上算保存到收到确认的往返，跨机时间需校准并报告误差。记录 `intentEnd / requestAccepted / planned / durable / published / hostApplied / reload / jsCommit / bound / frameCallback / present / actionVerified / recovered`，未发生的阶段留空。模型生成、排队、输入忙等待、离屏等待与本地计算分开报，同时保留含等待的用户端总时长。

| 负载 | 起点到终点 | 建议验收目标 |
|---|---|---|
| W1 真实任务区域改样式、插节点、改次序 | 已解析修改进入设备 Broker → 指定目标正确内容首次呈现 | 热路径各自 p95 ≤ 50 ms，整包 reload 为 0。另报用户发起到可操作及下次首开 |
| W2 改提醒判断 | Broker 接收已校验的输入请求 → 对应宿主第一次以新版本求值，主动触发标准测试事件 | 本地 p95 ≤ 100 ms。独立核对实际提醒和旧卡行为，不把 ACK 当上屏 |
| W3 手机端源码热切 | 热切 trigger 与实际 reload 两个起点都打点，分别至 JS Commit 与目标 Photon | 按现有契约分别对照。新建议为准备好 kit 的限定单文件 `liveui/apply` 受理至目标可用 p50 ≤ 500 ms，p95 ≤ 1 s。额外报告繁忙分组 |
| W4 新能力持续运行 | 源事实变化 → 对应 UI 正确可用，输入从触发 → 确认 | 不漏事件、不重复执行、不丢输入，报告 p50/p95、慢路径占比和资源增量。不能扣除现有 2 s 轮询后再报端到端 |
| W5 历史改色对照 | [#185](https://github.com/programmerguys/haipro-os/pull/185) 同一源文件保存 → 同持久性提交，另测保存 → 同像素呈现 | 约 4.6 s 是单例。46 ms 是挑战值，须新旧同机重跑。W1 的设备侧时间不能除进 W5。当前八 PR 不承诺已实现全链路百倍 |

**统计纪律**。每个设备、负载、刷新率和冷暖分组独立，G4 每格至少 20 次，建议每格 100 次，先固定预热轮数，再交错新旧顺序。记录成功、失败、挂起、拒收、晚回滚和未测各自数量。成功延迟报告排序后第 ceil(q × n) 个值，另报失败率和全体超时数。缺失目标帧不能填零或剔除后宣称全量成功。以相同工作负载旧 p50 / 新 p50 及旧 p95 / 新 p95 分别计算速度比。至少记录 PSS、CPU、掉帧、待机唤醒与新增订阅数，关闭功能后回到基线。明显回归须说明并重测。

**Photon 的识别**。现有 `HotCutCoordinator` 的 frame 是 Choreographer 回调，`liveui/apply.firstFrameMs` 为推算，两者都保留原名及代理标记。测试版本给目标层加与目标修订绑定的可识别标记，用 SurfaceFlinger、可归因帧统计与高速外拍交叉核对，验证实际内容、排除旧截图和错误卡，再执行一次无外部副作用的真实动作。无法归因时只报代理值，不能认领 Photon 或 p95 达标。

**总体目标**。预先冻结真实日常编辑样本集合和分类。无需重建 JS 且完成目标操作的次数 / 全部有效编辑请求，建议 ≥95%。支持的声明式能力中可定向撤销的项 / 所有已启用项，目标 100%。不支持的源码和宿主修改独立列账。任何确认过的输入、工作结果或授权决策丢失、重复执行业务动作、跨用户数据泄漏，均停止扩大启用范围。

### 7.3 联合故障矩阵

| 编号 | 必测操作 | 通过判据 | 责任 PR |
|---|---|---|---|
| A01 | 63/64 主题、并发写、旧清退、写盘失败、重开 | 不存在半场景，旧清退不杀新场景，恢复后读写一致 | 1 |
| A02 | pending、rejected、无 ID 拒收、晚回滚、杀 Broker、clean | 生效版本与实际槽一致，旧候选不复活，补偿可追溯 | 1、7 |
| A03 | 跨用户、切用户、伪造会话、普通 APK、授权后撤销 | 同一权限域的 GUI 与 Agent 一致，未授权读写均失败，原文不泄漏 | 2、6、8 |
| A04 | UI 行 ID 与任务不一致，同一 carrier、被淘汰任务、仅摘要 | 绑定准确，身份不清或信息不足绝不假装一致 | 2、8 |
| A05 | 树快照晚到，旧点击、重复序号、挂载丢失、原生模块缺失 | 旧投影不覆盖新代，重同步至多一次，未展示不报成功 | 3、6 |
| A06 | 中文输入、长按、二指取消、手势中更新、切后台再进 | 局部改动不重建编辑器，触点不挪，输入与命令只提交一次 | 3、4 |
| A07 | 正在流式回复或语音时切换，试用失败并恢复 | 同会话继续，无重复消息，音频间断可量化，未知执行结果不自动重发 | 1、4 |
| A08 | 同一事件双表试算、隐藏、历史缺口、锁屏和提醒预算 | 回放零外部效果，原始与合成查询分开，实际命中可解释 | 5 |
| A09 | 预览时切任务，过期计划、重复保存、关网后重开 | 过期目标拒绝，单次保存，离线仍执行已安装的本地定义 | 2、6、7 |
| A10 | A1 → B1 → A2 → C1 后只退 A2，资源不足与 base 变化 | B1、C1 保持，不能恢复项显式停用，工作事实不变 | 7 |
| A11 | A/B 先后完成、暂停提问、失败、断线、晚到与重复回执 | 组提示至多一次，成员普通完成不重复提醒，失败和确认不会丢 | 5、8 |
| A12 | 截图 linked、pending、删除、权限撤回、无来源 | 只引用核验通过的来源，不发送、不串图，复用同一套编辑与撤销 | 8 |
| A13 | 试用不提交、早期崩溃、篡改字节、降级重放 | 按现有机制拒绝或自动恢复，隔离坏包，无启动循环，黄金路径可达 | 1、涉及加载的 PR、8 |
| A14 | 无障碍、深浅主题、大字、旋转、掉线和边缘滑动 | 入口可发现，控件可操作，焦点不困住，原生 Home 和系统手势始终可达 | 3、4、6、8 |
| A15 | GUI 与 Agent 交替修改、读取、撤销，重启后再读 | 相同生效根、业务状态和错误。开启本机兜底时不能冒充 Broker 成功 | 2、6、7、8 |

### 7.4 最终验收的一次完整操作

1. 记录设备、版本、当前根、已有任务、草稿摘要、运行时代次与提示计数。先验证没有预装任务比较定义。启动两个有独立回合的受控真实任务，测试数据不含个人隐私。
2. 从 GUI 选择两项，由 Agent 读取相同目标。现场生成或组合能力，预览后应用。确认能力修订、两个 runRef、组成员映射与可点击区域一致。保持一个中文候选词未提交。
3. A 先完成。详情可查，普通完成不弹，B 保持运行。在原界面只修改比较的展示规则。定字验证内容、光标及原任务不变。
4. B 发起一次需用户处理的真实请求，确认只有一个正确入口，由验收人明确选择后继续。B 完成，查看差异及两份对应证据，点击回到原始条目。再投一次相同上游事件，不能重做比较结果的外部提示。
5. 单独撤销刚才的显示修订，确认计算结果和其他能力不变。撤去整项组合能力，原任务和历史结果仍可查。重启并核对激活根及无重复通知。
6. 对已有来源截图安装引用能力，分别从 GUI 和 Agent 读回定义与可编辑草稿。停用后确认截图归属、来源和用户文字未改。重复一轮无来源截图，明确显示缺失原因。

## 8. 测试命令与证据交付

### 8.1 现有脚本

以下命令从仓库根目录执行，使用项目已有 JDK、Kotlin、Android SDK 和 Node 环境。部分脚本生成构建产物或准备依赖。按 PR 在各自独立的工作目录运行。脚本内若显式枚举 Java 源，新增依赖必须同时接入，不能只让 IDE 编译通过。

**B1 · 补丁、账本与场景**

```bash
set -e
for suite in families hotpatch liveui evolve livedata livemorph; do
  bash "system/assistant/test-liveos-${suite}-host.sh"
done
```

**B2 · 任务、开放入口与截图**

```bash
set -e
for suite in core tasks rules saved fleet field island-payload; do
  bash "system/assistant/test-fusion-${suite}-host.sh"
done
bash system/assistant/test-agent-gateway-host.sh
bash system/assistant/test-system-ai-host.sh
bash system/assistant/test-native-turn-skills-host.sh
npm run check:fusion
bash system/notebook/test-host.sh
```

**P · 共享内核、镜像与策略总线**

```bash
set -e
bash system/live-kernel/test.sh
bash system/assistant/test-liveos-policy-bus-host.sh
scripts/haipro live policy gen-builtins --check
npm run check:island
python3 -B tests/recents-patches.test.py
```

**S · 状态与后台运行**

```bash
set -e
bash system/live-kernel/test-state.sh
bash system/assistant/test-liveos-turn-detach-host.sh
```

**J · Agent App**

```bash
(
  set -e
  cd system/agent-app
  node --test src/genui/*.test.mjs src/native/{hotCut,hotBundleCommit,stateCells,voiceHotCut}.test.mjs src/chat/chatHotCutKeeper.test.mjs src/model/{projects,taskListView,taskRun}.test.mjs src/liveshell/livingOs.test.mjs
  npm run typecheck
  npm run lint
  npm test
)
```

**K · Android**。在 Agent App 已有生成的 Android 工程可用时执行 Gradle。新增原生文件通过既有模块或配置插件接入，不手改生成目录。发布验收另运行项目正式构建。

```bash
(
  set -e
  cd system/agent-app/android
  ./gradlew --max-workers=4 :taku-agent-bridge:testDebugUnitTest :taku-home:testDebugUnitTest
)
(cd system/agent-app && npm run build:android)
```

**当前 #196 已存在的只读设备查询**。下面的命令不会创建任务或变更配置，输出可能含个人数据。只在指定测试环境执行，证据需脱敏。先核对运行的版本与配置，不能以自有 UI 的本地兜底回答替代真实 Broker 结果。

```sh
D=content://org.agentos.assistant.open-access
content call --uri "$D" --method evolve/status
content call --uri "$D" --method liveui/status
content call --uri "$D" --method livedata/status
content call --uri "$D" --method livemorph/status
content call --uri "$D" --method policy/ports
content call --uri "$D" --method fusion/task/list
content call --uri content://org.agentos.agent.home-assistant --method fusion/state
```

### 8.2 新增测试的归属

| PR | 建议新增的实际入口或用例 | 至少带走的证据 |
|---|---|---|
| PR1 | `system/assistant/tests/liveos-{evolve,hotpatch,liveui,livedata,livemorph}/` 各扩原套件，增加 `spec/live-capability/fixtures/` | 原错误能复现，修复后内存、磁盘、投递和重启回读对照 |
| PR2 | 新 `system/assistant/test-livecap-host.sh` 与 `tests/livecap/`，扩 `AgentGatewayProtocolTest`、`OpenAccessHaiproForwardTest`、设备权限探针 | 两入口同源回读、跨域拒绝、并发版本冲突 |
| PR3 | `J/genui/` 节点与失序测试、K 原生 lease 与渲染测试，新增 `flavors/haipro/liveos/bench/target-frame.py` | 目标像素标记、动作回执、分段时间、reload 计数 |
| PR4 | `J/native/`、`J/chat/` 状态测试，K/H 的输入屏障与音频测试 | 输入法候选、锚点、取消路径和持续流的原始序列 |
| PR5 | P 的 decision 回放、B 的 policy-bus、H 的 notch 与 handoff 测试 | 输入与原表摘要、命中行、候选差异及零效果证明 |
| PR6 | `J/chat/` 编辑状态机测试，新增 `flavors/haipro/liveos/acceptance/edit-here.sh` | 选择、预览、应用、撤销录像及 GUI ↔ Agent 两向回执 |
| PR7 | 扩 `test-livecap-host.sh` 的历史与故障组，B1 的 clean 和重启交叉用例 | 写前后根摘要、依赖图差异、故障恢复和导出检查 |
| PR8 | 新 `flavors/haipro/liveos/acceptance/task-pair.sh`、`screenshot-reference.sh`，扩 `system/notebook/test-host.sh` | 独立回合证据、组结果出处、通知次数、撤销前后业务摘要和第二对象复用证明 |

新增设备脚本必须显式指定设备、测试用户和构建版本。前置条件不满足给出具体错误，不能换成探针任务后报通过。每次运行记录 `git rev-parse HEAD`、APK 与 Broker 摘要、ROM、受影响模块、测试入口、输入数据版本、样本数、失败样本、回滚状态和复验命令。

建议每次写到 `evidence/live-os/N<编号>/<sha>/<runId>/` 下，包含 `run.json`、`operations.jsonl`、`targets.jsonl`、`failures.jsonl`、`summary.md` 和允许保留的脱敏画面。记录格式最少包括 `traceId / operationId / route / objectHash / revision / surfaceId / phase / monotonicNs / outcome / reason`。真实用户数据、消息原文、源截图、私钥和设备凭据不进入仓库。大文件按现有证据管理方式保管并在状态页给出路径和校验值。

### 8.3 编写本稿时复核的基线

- 当前本地 main 与 GitHub 最新合并 PR 均为 #196。PR1 至 PR8 未实施。本文新增操作和第 8.2 节新入口目前不可执行。
- 对 `b61e3f26` 重跑 J 的聚焦 Node 列表，112 项通过。`npm run typecheck` 通过。`npm run check:fusion` 通过，19 组夹具符合预期，86 个文件的规则扫描无违规。
- 全量 `npm run lint` 已运行，4 个既有脚本共 22 个 `Buffer no-undef`。范围为 `scripts/build-evolve-kit.cjs`、`scripts/build-liveui-kit.cjs` 及两份对应测试。先明确基线和责任人，在独立提交中按现有 Node 约定修复并复跑，不能用关闭 lint 或抬高阈值取得绿灯。
- 历史主机探针的场景部分使用主线 Java 服务与记录器，账本部分注入下游结果。它们只证明对应逻辑缺陷。此稿未重跑完整构建、整套 JVM、模拟器、Pixel 9、远程委派或 ROM 验收。

## 9. 发布次序与退出条件

| 阶段 | 暴露范围 | 可以进入下一阶段的条件 |
|---|---|---|
| A | 旧功能加回执，暂不启用新行为 | 拒收、延迟、晚回滚和场景清退全部可解释，黄金恢复可用 |
| B | 测试用户诊断与只读回放 | 两条真实任务身份可区分，GUI 与 Agent 同源，候选回放零副作用 |
| C | 隔离 AVD 与指定 Pixel 测试账户 | 任务区域真实可用、输入不丢、单独撤销不改其他能力、性能有完整分布 |
| D | 主动打开「修改这里」的自有任务表面 | 预览、试用、保存、撤销可全程在手机完成，老版本降级明确 |
| E | 两任务比较与截图引用分别启用 | A01–A15 完成，升级、断网和误回滚观察通过后才扩大范围 |

**部署顺序建议**。先保留当前可工作的 APK、Broker、源码基线和救援路径。按现有发布流程安装兼容旧客户端的 Broker，再安装 Assistant 与 Agent App，必要的 SystemUI 和 Launcher 镜像跟随匹配构建。重新验证基线与 kit，查询支持的协议和宿主后按对象启用。先跑单任务、再跑双任务、最后打开截图能力。旧版任一参与者报告不支持时维持原体验。

**退回顺序建议**。先停止新增绑定，撤销未发布意图并提高代次。再解除临时抑制，切回上一健康能力根并核对草稿和任务。需要回退包时按原热槽、原生壳和 Broker 的恢复路径处理，最后重读真实运行版本。禁止清空用户数据。若目标不可用而状态仍报成功、出现跨域访问、丢失定字、重复外发、漏掉真实确认或自动回滚循环，该对象立即停止扩量，保留复现材料再修复。

### 首个工作日如何分派

1. **PR1 负责人**先写失败断言与回执 schema，再改服务。把 63/64 主题、陈旧拒收、候选被误读和 late rollback 固定为第一组回归样本。
2. **对象与界面负责人**用同版样本核实 Task 解析、绑定和空挂载接口。与输入负责人确定谁持有触点、谁允许换树。
3. **策略负责人**冻结一次决策的记录格式与双入口提醒测试，列清 shell 补丁生成边界。三个组先对齐 `runRef`、`operationId` 和代次，独立 QA 只按已合入的真实依赖复核。

**最终决策标准**。除了两项功能通过，新增 Screenshot 时必须能说出哪些代码完全没有再写。能在第二种对象上复用对象注册、编辑、展示、回执和撤销，才证明这八个 PR 形成了可继续演进的系统。
