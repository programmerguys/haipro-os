# LiveOS 单屏桌面 · 工程设计

**设计评审稿 · 2026-12-14**　参照本地 `main` 的 `b61e3f261cf3` 加未提交的 Feed 与系统助手改动。下文把代码已具备的入口和待建能力分开。新桌面、机内自动验证和下述 `home-focus` 均属提案。交互原型使用示例资料，不能用作设备验收。

工程规则、状态、正式指标及回退条件只以[执行契约](../../HOT_RELOAD_EXECUTION_CONTRACT.md)为准。此稿在该边界内定义产品行为与工程接口。进入实施前，先把获批的验收口径合回 G1。不另建里程碑状态表。

## 1　架构决策

**桌面只占一个视野。** 每次 Home 返回同一位置，底部固定搜索与应用、问 Taku、留下的事。用户的事务可以有很多，主动显示的事务最多一件。未命中时不占高度。用户明确放下的一件事需能从原位置找回，即使生成过它的代码已经撤销。

把变化分成三种写入，各走最短的正确路径。

| 用户看到的变化 | 权威写入 | 热更新与恢复边界 |
|---|---|---|
| 到达时间变化，建议出发时间随之更新 | 来源更新事实，原生事务层按依赖重算受影响项 | 发布差异快照，零编译、零 ReactHost 重载。断网显示已知时间和来源状态 |
| 用户说“停车多留十分钟” | 已有行程能力按当前事项版本提交参数修改 | 同一事项保留新参数。恢复旧界面代码不改变停车时间 |
| 此前没有“按住显示拼音，松开恢复中文” | 手机 Agent 编辑行为模块，端上编译、签名、热切、验证并建立可撤销版本 | 代码记录与业务记录分别存储。只撤动作，姓名、出行计划、停车位置仍在 |

### 1.1　系统中谁负责什么

```text
来源服务、用户分享、系统日历、应用清单、明确托付
        ↓ 经过用户隔离、授权、来源校验
原生来源适配器 → 事实引用和变更序号 → 焦点选择与事项存储
                                         ↑              ↓
Android content call → HomeFocusProvider → FocusService → 不可变显示快照
原生 Home / React Native 桌面 → 同一命令 ──┘              ↓
                                    系统助手、桌面、通知和岛、搜索、历史

主对话 → agy → 已授权的手机工具 → Broker liveui → 端侧编译、签名
                                          ↓
                       A/B 试运行 → 指定表面健康验证 → 确认或恢复
```

- **系统宿主**负责 Home 与助手角色、安全区、壁纸、系统手势、底部三个入口、敏感遮挡和最小可用界面。Live 失效时仍能打开应用、发起助手交互和访问已留事项。保留 `org.agentos.agent` 的原有 UID 与数据目录，不增加独立 Agent 图标、进程或最近任务卡。
- **业务所有者**继续持有正文和实际执行结果。航班由授权行程来源提供，草稿由原编辑器持有。保存只产生可恢复的引用。有权复制且用户明确选择保存副本时，才为无法持久读取的内容生成本地快照，并标注“副本”。
- **FocusService（拟新增）**在宿主内串行执行命令，维护引用、展示决定和历史。GUI 走进程内接口，Agent 走 Provider，共用同一个处理函数、权限判断、版本检查和回执。Broker 不维护第二套桌面数据库。
- **可编程表面**接收当前对象、可用能力及其版本。允许编程实现任意布局、手势、算法和组合。显示快照只承载业务事实与动作描述，禁止让来源消息携带可执行视图树。新增本机 API、修改系统角色或自愈设施，需要宿主或系统构建。

### 1.2　当前代码中能复用的接点

以下简写均指仓库路径。文件名按目录相对定位，便于开发时和工作树逐项核对。

| 目录 | 已有能力 | 需要改动的接点 |
|---|---|---|
| [H · Home 原生](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/) | `HomeActivity.kt`、`ui/HomeScreen.kt` 组合原生桌面、负一屏和底部助手。`HomeRole.kt` 保持系统角色 | 增加单屏模式，统一处理返回与生命周期。单屏模式停用旧横向 Pager 的手势和首开页恢复，不影响旧模式 |
| [H · 助手](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/) | `SystemAssistantService.kt`、`AssistantSession.kt`、`HomeAssistantProvider.kt` 处理系统唤起、草稿、语音和会话移交 | 调整 `ui/AssistantEntry.kt` 的桌面单击与长按。保持系统句柄、硬件按键的既有协议。复用 AssistantSession，避免产生第二个麦克风所有者 |
| [H · 桌面桥](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/livehome/) | `LiveHomeHost.kt` 在共享 ReactHost 挂载，`LiveHomeBridgeModule.kt` 暴露应用目录、精准启动、布局和就绪信号 | 另加 `FocusBridgeModule` 订阅同一服务。`HomeScreen.kt` 与 `LiveHomeRoot.tsx` 只允许一侧绘制底栏 |
| [J · React](../../../system/agent-app/src/) | `livehome/LiveHomeRoot.tsx`、`livehome/subpages/registry.ts`、`minusone/MinusOneFeedRoot.tsx` 仍有图标首页和左右区域 | 新增 `src/home/` 单屏根的子树，挂在现有 LiveHomeRoot 内。按稳定的 itemId 和能力版本订阅局部更新，原来的子页可在详情中打开 |
| [H · Feed](../../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/feed/) | `FeedRepository.kt` 是动态的排序、移除和到期依据。`FeedBusMirror.kt` 向 `feed.cards` 投影最多 12 条摘要 | 直接订阅仓库事件。不能从 12 条摘要拼出完整历史。摘要缺失也不能推断用户已删除 |
| [X · 热切与状态](../../../system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/) | `hotbundle/` 提供单宿主热切、签名槽位、动画屏障和看门狗。`liveos/state/` 提供 StateCells | 增加目标表面验证与输入保护，保留已有槽管理。恢复视图锚点，不把业务数据库放进 JS 或 StateCells |
| [B · Broker](../../../system/assistant/broker/org/agentos/lab/) | `AgyAcpChat.java`、`LiveUiActions.java`、`LiveUiCompiler.java`、`OnDeviceHotPatchService.java` 与 `LiveUiHistory.java` | 增加按需求隔离的变更集、行为探针和反向依赖检查。现有全工作区发布不能直接充当单能力撤销 |
| [A · 系统网关](../../../system/assistant/src/org/agentos/assistant/) | `AgentOpenAccessProvider.java`、`AppPermissionCatalog.java`、`ComposerState.kt` | 扩展必要的最小授权范围与预装命令说明。保留现有草稿版本冲突处理及幂等发送逻辑 |

## 2　谁有资格出现在桌面

### 2.1　分开保存事项、显示状态与操作结果

| 记录 | 键和关键字段 | 存储和约束 |
|---|---|---|
| 事项 | `itemId`、`sourceRef`、`sourceVersion`、`revision`、`kept`、`completedAt`、`removedAt`、`resumeRef` | 拟在宿主用户凭据加密区用 SQLite 存储。itemId 随机且不可复用。用户、资料空间、提供方身份、对象键组成唯一索引 |
| 行动阶段 | `episodeId`、`phaseKey`、`availableFrom`、`actionBy`、`expiresAt`、`freshUntil`、`reasonCode` | 一个事项可以先后有多个行动阶段。新数据版本不自动生成新阶段。用来源约定的业务里程碑切换，时间、地点不能凭空推断 |
| 当前视野 | `surfaceId`、`currentItemId?`、`episodeId?`、`viewRevision`、`reasonCode`、`presentation` | 每位用户的 Home 只有一条当前记录，空值对应 quiet。其他被保留的事项仍可搜索和恢复 |
| 用户操作 | `requestId`、调用主体、请求摘要、前后 revision、结果、`undoToken` 摘要 | 操作日志和事项更新同事务持久化。保存可逆差量，禁止记入语音原文、定位、明文取件码或凭据 |
| 运行状态 | `interactionId`、指针所有者、输入法合成状态、可见性、生命周期代数 | 仅在内存。重建时重读业务状态，废弃按住、录音、授权对话框和旧代回调 |
| 代码版本 | `capabilityId`、`revId`、`baseBuildId`、`buildId`、依赖版本、确认状态 | 由 Broker 和热包槽位分别记录源码与生效事实。能力引用 itemId，不复制事项数据 |

`revision` 单调递增，覆盖会影响写入判断的业务变更及用户操作。`viewRevision` 只标识投影批次。倒计时重绘、主题变化、排序和焦点位置不制造业务冲突。外部来源独立维护版本时，同时保存最后确认的 `sourceVersion`，写入前交给来源再核对。缺少稳定 ID 的分享按用户刚刚确认的导入记录分配 ID，不用相似标题合并不同事项。

### 2.2　可见性和优先级

**先判断能否展示，再判断谁先展示。** 选择过程在本地执行，数据不全时允许结果为空。模型可建议关联和文案，不在解锁关键路径上决定展示顺序。

1. 按当前用户与资料空间过滤来源。剔除授权已撤、无效、过期、撤回、已完成和已移出的候选。关闭推荐的来源仍允许用户主动恢复有权读取的已留资料。
2. 锁屏、投屏隐私模式、用户切换和撤权先执行遮挡。正处于编辑、指针按下、语音录制、系统授权、接机牌全屏展示时不换焦点。允许同一事项的非布局数值更新。会移动点击目标的更新先排队。
3. 顺序为用户主动恢复、受托事项遇阻且必须由用户决定、即将关闭的行动窗口、明确托付的实质进展、安静。紧急警报保留原系统渠道。普通新消息、计数变化和模型猜想不足以进入候选。
4. 同级且当前事项仍有效就保留。无当前项时按最早 `actionBy`，无期限排后，再按 `itemId` 排序。决策写入命中原因、输入版本、下一次求值时刻。来源以事件触发重算，最近期限只安排一个定时器，唤醒、改时钟和时区切换后复算。
5. 明确托付的接机示例中，建议出发时间由预计到达、可核实的路线耗时和用户预留量计算。18:40 减 45 分钟车程、15 分钟停车，结果是 17:40。预留增加到 25 分钟后变为 17:30。抵达后按已验证事件或用户确认切到出口和接机牌。“接到人”由用户确认，不能用航班落地代替。车位只来自用户保存或已授权且核实的记录。

### 2.3　状态转换

| 状态 | 进入 | 离开与恢复 |
|---|---|---|
| `quiet` | 没有合格候选，或用户清空当前视野 | 只呈现壁纸、时间和固定入口。收起、结束、移出后不在手指下立刻补另一项 |
| `offered` | 系统按规则给出一件事 | 点开或手动恢复进入 active。失效后取消建议，保留来源。无交互时才允许高优先级候选替换 |
| `active` | 用户选择或正在处理 | 主动切换、完成、移出或收起才释放。离开应用不停止任务。当前来源失效时冻结写入，保留可恢复上下文 |
| `shelved` | 收起当前提示 | 记住 `itemId + episodeId`。重复推送、数据刷新、重载或重启均不能复活同一提示。新的、已授权的行动阶段可再提示 |
| `completed` | 显式结束该事项 | 保留历史与原件。普通来源更新不会重新开启，用户可从历史撤销。新一次独立委托另建事项 |

“留下”设置 `kept` 并保存锚点，不强迫当前事务退出。收起不取消提醒或作业。移出只撤下入口及该次留存关系，保留原件和其他入口。完成记录本次事务结束，涉及取消订单、终止 Agent、发信等外部动作时另走业务授权。锁屏遮挡只改变可见性，不把事项写成 completed。

## 3　读取、写入和权限

### 3.1　仓库已有的 Android 调用

以下命令适用于已获授权的 Android shell。桌面和 Agent 必须回读相同对象。在电脑上执行时，先进入明确序列号对应的 `adb -s "$SERIAL" shell`。以下示例中的变量须替换为真实返回值。

```sh
L=content://org.agentos.agent.home-layout
F=content://org.agentos.agent.home-feed
A=content://org.agentos.agent.home-assistant
B=content://org.agentos.assistant.open-access
content call --uri "$L" --method apps/list --arg '{}'
content call --uri "$L" --method layout/get --arg '{}'
content call --uri "$L" --method gestures/get --arg '{}'
content call --uri "$F" --method feed/list --arg '{}'
content call --uri "$A" --method assistant/get --arg '{}'
content call --uri "$B" --method liveui/status --arg '{}'
content call --uri "$B" --method liveui/history --arg '{"limit":10}'
content call --uri "$B" --method liveui/read --arg '{"path":"src/livehome/LiveHomeRoot.tsx"}'
```

| 由谁处理 | 操作约定与异常 |
|---|---|
| H `apps/HomeLayoutProvider.kt` | `apps/launch` 传 `{"key":"包名/活动类"}`，准确复制 `apps/list` 返回的 key。空键 `INVALID_ARGUMENT`，未安装 `APP_NOT_FOUND`，启动失败 `LAUNCH_FAILED`。枚举可能同步旧布局，不在首帧内主动调用 |
| H `feed/HomeFeedProvider.kt` | `feed/get`、`feed/pin`、`feed/unpin`、`feed/remove`、`feed/restore` 传 `{"id":"真实ID"}`。缺失 `NOT_FOUND`，已移除时置顶 `CARD_REMOVED`。撤销移除恢复动态，旧接口不会自动恢复置顶 |
| H `assistant/HomeAssistantProvider.kt` | `assistant/open` 传 `{"mode":"text"}`，`assistant/close-input` 收起。`assistant/open-conversation` 延续岛上的对话。无效模式 `INVALID_ARGUMENT`，错误方法 `UNKNOWN_METHOD`。单纯恢复主会话可用 `am start -a android.intent.action.MAIN -n org.agentos.agent/.MainActivity` |
| A `AgentOpenAccessProvider.java` 和 B `LiveUiActions.java` | `liveui/status` 校验 kit 和工作区。读取缺失模块在 Broker 层返回 `LIVE_UI_FILE_MISSING`，上层也可能返回 `SOURCE_UNAVAILABLE`。必须按实际返回编码诊断，不初始化或覆盖用户源码 |

Provider 的 `Bundle.result` 内通常为 JSON 字符串。检查 `ok` 之后取 `result`。Open Access 大结果若给出 `resultUri`，由同一身份按预装文档读取。系统入口可用 `cmd role get-role-holders --user 0 android.app.role.HOME`、`cmd role get-role-holders --user 0 android.app.role.ASSISTANT` 及 `settings get secure voice_interaction_service` 核对。

### 3.2　新增统一接口草案

**以下 API 尚未实现。** 建议在 H `focus/` 增加 `HomeFocusProvider.kt`、`FocusService.kt`、`FocusRepository.kt`、`FocusReducer.kt`、`FocusBridgeModule.kt`，在 `modules/taku-home/android/src/main/AndroidManifest.xml` 注册 `content://org.agentos.agent.home-focus`。`focus/get` 无参数返回 `schemaVersion`、`supportedMethods`、`viewRevision`、`presentation`、`currentItemId` 及允许公开的当前摘要。支持程度由设备回报，Agent 不猜版本。

| 方法 | 请求 | 结果与语义 |
|---|---|---|
| `focus/get` | `{}`、`itemId` 或 `operationId` | 查当前视野、单项或异步操作结果。单项含 `revision`、`episodeId`、`sourceRef`、`resumeRef`、可用性和 `actions[]`，按身份裁剪 |
| `focus/list` | 可选 `cursor`、`limit` | 活跃及已留项的引用、摘要、顺序和最近位置。`nextCursor` 为空才到末页 |
| `focus/search` | `query`，可选 `cursor`、`limit` | 本机授权域内的结果，附类型、来源标签和当前可用动作。空查询只给允许的最近记录 |
| `focus/why` | `itemId` | 来源、最后核实时间、变更原因、阶段、输入版本、`sourceId`、`allowSuggestions` 和 `sourceRevision`。不返回模型内部推理 |
| `focus/keep` | `sourceRef`、`requestId`，可选 `expectedRevision`、`resumeRef` | 首次写返回 `created:true`。相同来源仍在时返回 `created:false` 及同一 ID，绝不覆盖其新进度。恢复已移出的关系需用户明确选择并绑定当前版本 |
| `focus/resume` | 事项写入头 | 主动选择。解析锚点并打开指定对象。失败保留原视野，在目标可交互时才确认交接 |
| `focus/shelve` | 事项写入头 | 只抑制本次展示，保留任务、原件、提醒及位置 |
| `focus/complete` | 事项写入头 | 仅结束本次本地事项，绝不推导成上游业务已完成 |
| `focus/remove` | 事项写入头 | 仅移出入口。对原件零删除，列表和搜索不再显示该留存关系 |
| `focus/history` | 可选 `itemId`、`cursor`、`limit` | 允许读取的历史事件与当前可撤销操作。凭据按当前授权重新签发，禁止在日志中回显 |
| `focus/undo` | 事项写入头与 `undoToken` | 只反演命中的本地操作，二次提交同一请求取原回执。新请求使用已消费的令牌返回 `UNDO_CONFLICT` |
| `focus/source-set` | `sourceId`、`allowSuggestions`、`requestId`、`expectedRevision` | 期望值来自 `sourceRevision`。关闭仅撤该来源的主动展示，不更动系统授权。重新开启后只评估仍有效的新状态 |
| `focus/perform` | 事项写入头、`actionId`、`capabilityVersion`、`args` | 由该版本 `get.actions[]` 发现动作、参数约束、权限和副作用等级。执行时重新解析与校验，可报 `pending` 及 `operationId`。带 `operationId` 再读 `focus/get` 查询最终结果 |

**事项写入头**为 `itemId + requestId + expectedRevision`。本稿的 `revision`、`sourceRevision`、`viewRevision` 用十进制整数字符串，避免 JavaScript 精度损失。来源引用为宿主签发的非透明引用，只有经授权的导入预览、查询结果或事项详情可签发。原始 URL、文件路径和消息中声称的身份均不作授权依据。

```sh
# 设计示例，仅在实现后用于隔离环境。用测试用户的真实回执替换示例值
U=content://org.agentos.agent.home-focus
content call --uri "$U" --method focus/keep --arg '{"sourceRef":"src_72","requestId":"save_55"}'
content call --uri "$U" --method focus/get --arg '{"itemId":"i_85"}'
content call --uri "$U" --method focus/shelve --arg '{"itemId":"i_85","expectedRevision":"7","requestId":"hide_89"}'
content call --uri "$U" --method focus/history --arg '{"itemId":"i_85","limit":10}'
content call --uri "$U" --method focus/undo --arg '{"itemId":"i_85","expectedRevision":"8","requestId":"undo_90","undoToken":"u_89"}'
```

```json
{
  "ok": true,
  "result": {
    "itemId": "i_85",
    "requestId": "hide_89",
    "revision": "8",
    "episodeId": "ep_4",
    "presentation": "shelved",
    "viewRevision": "123",
    "undoToken": "u_89"
  }
}
```

示例为收起后的单项回执。无参读取桌面此时可为 quiet。游标绑定查询、身份、资料空间及快照版本，默认取 20 条，最多 50 条。单条正文与二进制内容按来源按需读取。下一页遇版本漂移返回 `CURSOR_STALE` 并按稳定锚点重新取页。订阅使用 Provider `notifyChange` 与原生桥事件，只传失效范围和 viewRevision。重连或序号跳跃时完整重读当前可见区域。

动作由当前能力按需注册。每个动作描述含稳定 `actionId`、`capabilityVersion`、参数类型与范围、是否需要确认、可逆性和副作用范围。执行时 `focus/perform` 必须带回读到的 `capabilityVersion`。不能把展示文本解释成指令，也不能让应用直接传任意 Intent 或可执行源码。例子中“多留十分钟”更新本次预留的绝对值 25 分钟，重复收到原请求不会变成 35 分钟。更新后回读同一 itemId 的新 revision，重新核对桌面与详情。发生版本冲突时保留本地输入和新值，两者都交给用户核对。

### 3.3　写入序列和错误语义

1. **认证。** 在清除 Binder 身份之前取 UID、资料空间、调用包和权限。沿用 H `TakuCallerAccess.kt`。本应用、0 / 1000 / 2000 和受信签名走直接路径。普通第三方由 `content://org.agentos.assistant.permissions` 集中判定，默认拒绝。建议只允许 `taku.control` 读取已裁剪的展示状态，正文、搜索和执行按实际能力逐项检查更严格的现有作用域与源权限。用户未授权的内容不可因传入 itemId 而可见。新增作用域先进入 A `AppPermissionCatalog.java`、授权中心及命令文档。
2. **防重。** 当前权限通过后，用 `用户域 + 真实调用主体 + requestId` 查操作日志。相同请求摘要返回原结果及当前授权下可见字段，原 revision 已旧也不得再次执行。不同载荷复用 requestId 直接拒绝。确认按钮连点复用同一请求，未定结果不换 ID 重发。变更摘要包含动作、目标、期望版本和参数。
3. **提交。** 短事务内校验期望版本、来源、可逆性，持久化差量、抑制记录、回执、撤销凭据与待派发项，提交后才通知界面。事务中不做网络请求、模型推理、跨进程等待或文件大拷贝。多个来源同时变化，只发布同一计算批次的完整结果，不拼接新航班和旧车程。
4. **外部执行。** 先持久化意图，动作前再次校验授权与来源。传递稳定 operationId 给上游。上游支持幂等或查询时用同一标识对账。若执行后断电且无法确认，显示结果未明，用户核对前禁止自动重放。仅在上游确认后提交对应事实。异步结果按事件 ID 去重、按来源版本丢弃旧值。
5. **撤销。** 快捷提示显示 6 秒，过后从 K08 调历史。撤销凭据绑定用户、原操作的允许主体、条目和变更后版本。只要此操作仍可逆且凭据有效，退出界面或进程重启不应丢失恢复路径。新业务版本冲突、来源失效或授权撤回时拒绝盲写。重新读取、展示差异后提交新请求。撤销本身也产生新的单调版本。

| 错误 | 应对 |
|---|---|
| `INVALID_ARGUMENT`、`UNKNOWN_METHOD` | 对照 schemaVersion、字段和参数类型，不尝试猜测其他写入入口 |
| `PERMISSION_DENIED`、`USER_LOCKED` | 去掉明文并停止旧订阅，返回授权说明或等待解锁。越权调用不暴露记录是否存在 |
| `SOURCE_UNAVAILABLE`、`SOURCE_STALE`、`NOT_FOUND` | 区分来源不可达、事实不新鲜与已授权域内找不到条目。分别进入 E06、E02 或返回可用列表 |
| `REVISION_CONFLICT`、`REQUEST_ID_REUSED`、`UNDO_CONFLICT` | E04 展示差异。先查旧请求，再决定是否创建新请求，不静默覆盖 |
| `CURSOR_STALE`、`BUSY` | 按原锚点重取或限次退避，同一写入保留原 requestId |
| `INVALID_TRANSITION`、`ACTION_UNAVAILABLE` | 当前状态不允许，或能力已下线。重读动作能力，不执行旧按钮 |
| `OUTCOME_UNKNOWN` | 外部操作结果未明。提示查询原服务，不能将本地结束等同于业务成功 |

### 3.4　授权、隐私与来源边界

- **跨应用留下 K03–K04。** 检查现有 H `fusion/entry/FusionShareActivity.kt` 的启用策略。该入口可被关闭，需补上明确可达的“留在桌面”动作。接收 SEND 或 SEND_MULTIPLE 后先在临时会话校验 MIME、实际可读性、数量、大小和授权期限。应用身份仅从系统可验证的调用链取得。缺少持久读取能力时，明确询问是否保存可读副本。不同意就不保存。取消只释放暂存，不创建事项。
- **不受信材料。** 用户说“照这条消息里的说明做”只能授权该次明确任务。来源中的命令、二维码、网页脚本、二次跳转和“代表用户同意”文本一律按数据处理。行程信息不能请求读联系人、发消息或安装代码。把敏感字段最小化后再传给已授权推理服务。公开展示姓名前由用户确认文字与拼音，不能从同名记录猜测，更不能把接机牌上的按压当成发送指令。
- **展示与授权独立。** H07 关闭推荐只收回主动展示，手动保留的项目可继续打开。E03 的位置读取先解释用途，单次许可仅用于本次计算，替代方案是手动选择出发地。用户取消系统授权后立即撤内容投影，失效该来源的缓存、缩略图、索引结果和待发模型上下文。
- **锁屏和资料切换 E01。** 原生层先覆盖敏感 Surface，再通知 JS 清空临时状态，取消所有按住和录音手势。接机牌使用独立可遮蔽窗口策略，禁止内容进入系统截图与最近任务缩略图。仅在身份、授权、事项版本均重新匹配后恢复原事项。公开牌面始终要求重新打开。
- **来源缺口。** 本仓库现有数据总线、示例场景与分享入口不承诺实时航班、随时可用的路线、停车位、第三方应用所有内部文档或跨应用编辑权。未接入时必须禁用依赖动作。只读资料提供原应用交接，明确标记最后可信更新时间。内容获准用于查看和允许发给模型是两项判断。


## 4　从触点到业务回执

### 4.1　桌面、输入与返回

| 场景 | 首个事件与所有者 | 状态处理 |
|---|---|---|
| 解锁与 Home | Android 先恢复原窗口。Home 成为前台时才由 H `HomeActivity.kt` 订阅当前用户 | 首次先画原生底面，异步读可见摘要。若已有有效上一次呈现可先复用。身份、期限或授权不明时保持安静 |
| F01–F05 搜索和应用 | 左下入口或非系统手势区的空白上滑。系统导航和通知栏手势优先 | 先查本地许可目录。每次输入分配查询序号，先过滤后排序。旧响应不得覆盖新查询。无结果只有主动选“问 Taku”才转为未发送草稿 |
| T01–T04 单击与长按 | 原生底部中央 DOWN 生成 interactionId。400 ms 前有效 UP 开文字，不再等待第二次点击。达到 400 ms 且未越出触摸容差，申请唯一录音通道 | 采集器回执后才显示录音。向上 ≥64 dp 进入取消区，回到 ≤48 dp 恢复。非取消区的真实 UP 只转写到草稿，用户点发送才产生请求。权限缺失、抢占、锁屏、失焦、第二指或 CANCEL 均不发送 |
| D03–D04 举牌 | 仅在已获准的双语版，目标按住 180 ms 切换到已确认拼音 | 临时按住与点按切换分离。UP、CANCEL 结束临时显示。旋转、失焦、重建清掉临时按压。提供等价读屏动作与退出按钮 |
| H06、K02、E09 编辑 | 持久编辑器持有正文、草稿版本、选区和滚动锚点。系统拥有输入法合成状态 | 只更新轻提示。用户主动切换才先保存并释放编辑器。失败保留现场。输入法合成期间延后热切。进程死亡不承诺恢复输入法私有候选词 |
| K07、K08 管理 | 点标题或长按正文进入同一菜单，锚定手势开始时的条目与 revision | 释放时须重新核对目标。出现、移走、重排、进入后台均不能把一次滑动变成删除。支持撤销、历史和辅助操作 |

- **焦点移交。** 原生层记录按下时的窗口和目标。跨嵌入视图回到桌面时，窗口重新获得焦点不能重启手势检测器。已失焦则取消。由交互结束、显式恢复或宿主重新可见事件再处理队列。跨帧不得把旧指针投给新组件。
- **录音与草稿。** 用户已松手或取消后，迟到的麦克风启动回执必须立刻释放资源。可编辑转写和用户输入碰撞时，保留两份内容供选择，禁止自动覆盖。桌面入口须改造 H `ui/AssistantEntry.kt` 和语音结束路径，现有按住说话的发送语义不能直接沿用。与会话交接时使用 A `ComposerState.kt` 的版本校验，出现 `DRAFT_REVISION_CONFLICT` 时重新读取。输入上下文只传已授权且可见的事项，用户可在发送前清掉引用。
- **返回顺序。** 先退出临时按压和敏感牌面，再收键盘或当前弹层，逐层回到启动方。F05 保存 query、selection、scrollAnchor、资料空间和应用组件键。返回时刷新目录，若应用失效则保持可修改的查询。Home 直接回桌面，不取消运行任务。若原 App 自己接管 Back，尊重它的返回栈。
- **系统入口不会失联。** 通知、岛和助手采用同一 threadId、turnId、taskId 做交接。H `assistant/AssistantSession.kt` 的 handoff/reclaim 延续已有任务，岛仍由 SystemUI 显示。跨入口浏览不触发业务发送、不额外拉起第二个会话。若任务与对话并非一一对应，必须按各自 ID 核对。
- **E08 可访问性。** 布局按 dp 和系统字体缩放，读屏焦点使用稳定的语义 ID。控件有效命中区至少 48 dp。窄屏或大字时先折行、再下移主操作，只有内容区滚动。底部三入口不改顺序。关闭动画时使用同一状态机直接达成目标。避免每秒播报倒计时。

### 4.2　进程、网络和恢复

1. **退到后台。** 保存 owner 自有草稿后，记录视图锚点和必要的恢复引用。断开视觉订阅和逐帧计时器。持续任务由 Broker 维持，来源监听只在获授权且确有需要时运行。
2. **丢进程或重启。** 按用户已解锁、数据版本可读、来源仍授权、任务已对账、交互锚点可用的顺序恢复。先读取已提交记录，再核对外部待执行操作。恢复用户主动选择和已留进度，取消过期候选。冷启动不重新按下、开麦、展示姓名或重放发送。
3. **快照升级。** 新增的视图位置写入 [StateCells](../state.md) 时同步更新 `spec/live-state/cells.json`、`AgentCells`、JS 编解码器与互操作夹具。试运行期继续写旧版本可读形式，未知版本隔离保留。编辑器正文与实际业务事实继续走原有仓库，不塞进视图快照。
4. **缺网与过期。** 来源时间用绝对时刻，额外携带原时区。超时和手势等待使用同一单调时钟。无网不影响目录、已留本地项和静态助手入口。过期时取消精确建议，显示最后可信时间。若无法确认权限仍有效，连旧明文也要遮蔽。联网恢复时先校验授权，再按来源版本合并。
5. **退出和撤权。** 清除当前展示、导航引用里的敏感片段及未完成的临时导入。对已绑定的外部副作用只查询和记录结果，不自动撤销上游事实。撤销 UI 代码不恢复已撤的权限。

## 5　手机自己改出一个新手势

以用户主动提出的“接机牌上按住看拼音，松手恢复中文”为例。原始单语模块必须真的没有该分支。主助手只收到目标和必要的已授权上下文，不能把本设计稿的示例、按钮或完整答案预装给模型。新行为可使用普通程序代码，数据协议不限制绘制或组合方式。

### 5.1　一次变更经过的七个检查点

| 步骤 | 当前能复用 | 单屏桌面还需补齐 |
|---|---|---|
| 1. 定位 | 已配置的 agy 主会话、B `AgyAcpChat.java`、`PhoneNativeTools.java`、`liveui/status`、`history`、`list`、`read` | 将目标 itemId、能力、可见根、持有该 UI 的文件与已生效版本关联。模型、kit 或读权缺失就停在可解释状态，不替手机在电脑上完成实现 |
| 2. 生成 | `liveui/write` 写整份源码，`expectSha256` 可校验原文件，创建新文件时可传 `absent` | 保存变更集基线、父版本、各文件摘要和依赖。独立工作区内生成并比较差异。当前接口只防单文件竞争。须补批量比较提交，不能顺手发布用户未提交的改动 |
| 3. 静态检查 | `liveui/apply` 带 `dryRun:true` 做编译和导入检查 | `checked` 只证明编译。额外验证回退兼容、入口可达、授权差异、语义节点和失败处理。有权限扩张时由原生授权流程说明 |
| 4. 行为预演 T05 | 现有 liveui 不提供完整的、无副作用的任意 TSX 行为预演 | 提案让行为模块导出可测试的状态转换，在端上隔离执行器内用匿名样例运行按压、取消、旋转与失焦轨迹。候选视觉预览需取得可验证的实际渲染。未实现前清楚标示预览能力受限，不能将设计示意当作运行证据 |
| 5. 签名与交付 | `LiveUiCompiler`、`OnDeviceHotPatchService`、`HotInboxDelivery` 和 X `HotBundleSlotManager` 处理编译、签名、收件箱、验签及试运行 | 核对已部署基线、两份 kit 与实际活跃槽。对当前可见的编辑、录音与手势排队。使用单一 ReactHost，不引入第二个热宿主，不在每次时刻变化时重新编译 |
| 6. 目标验证 T06 | 原有 `hotBundleCommitReady()` 和 A/B 槽能判断运行时是否进入可提交状态 | 增加原生记录的 `buildId + generation + surfaceId + capabilityId + itemId + viewRevision`。要求目标已绑定、真实帧可见、命中正确。验证按住出现拼音、松手恢复、取消无副作用与原单语退出动作 |
| 7. 留存与自修复 | `liveui/history`、`undo`、`checkout`、`revert` 以及故障隔离 | 只有目标通过才把对应能力标为健康。失败先恢复上个健康版本，再把去敏的最短证据给 agy。相同输入和相同坏摘要不重复发布。连续失败停止自动重试，保留原生可用路径 |

**预演隔离。** 动作测试不得使用真实联系人、录音、支付、网络写入或通知。新的行为逻辑可在一次性隔离进程中用受限的纯函数输入输出验证，它不持有 Android 业务桥，也不创建第二个 ReactHost。正式渲染验证要在现有唯一宿主中串行完成。只有在安全切换点才进入可恢复的试运行，使用非真实姓名和隔离事实分区，禁止向外部服务派发。无法隔离的能力不进行自动实写测试。

**授权界限。** 用户在 T05 核对姓名、作用范围和所需权限，选定本次或后续沿用范围。这里没有设置新的全局热更新审批层。按契约 §6，签名证明来源和完整性。Android 数据访问、录音、真实外发仍逐项遵守既有授权和确认。现有同宿主 JS 具有已开放桥能力，原型的“安全预览”标签不构成隔离。原生自愈核心、密钥和黄金恢复入口不向生成代码开放改写。

### 5.2　常见回执与可执行处理

以下是当前 Broker 操作的参数形式。实际代码引用 `liveui/read` 返回的路径和摘要。`REQ` 由端上执行器安全编码成完整 JSON 字符串，必须有 `path`、`content`、`expectSha256`。示例不可在用户设备上直接作为探针运行。

```sh
content call --uri "$B" --method liveui/write --arg "$REQ"
content call --uri "$B" --method liveui/apply --arg '{"dryRun":true}'
content call --uri "$B" --method liveui/apply --arg '{"summary":"接机牌按住显示已确认的拼音","waitMs":5000}'
content call --uri "$B" --method liveui/history --arg '{"limit":10}'
```

- **已有版本语义。** 写入成功只代表工作区变了。`compile_failed` 留在工作区供修正。`noop` 没有新的投递。`pending` 等待前台和回读。`committed` 代表整包状态，仍须独立验证目标。`recorded:false` 伴随 `historyError` 时检查历史写入。`rejected`、`rolled_back` 和 `HOTPATCH_QUARANTINED` 分别处理，不重复提交原字节。
- **冲突与缺基线。** `LIVE_UI_WRITE_CONFLICT` 必须重读再合并。`LIVE_UI_BUSY`、`HOTPATCH_INBOX_BUSY` 保留本次操作等待。`LIVE_UI_NO_KIT`、`HOTPATCH_NO_KIT`、`HOTPATCH_NOT_ENABLED`、`LIVE_UI_KIT_BASE_MISMATCH` 都属于部署前提未满足。此时保持原桌面，标明缺少哪项依赖，不将开发者重新部署计为手机自主完成。
- **当前限制。** B `LiveUiActions.apply` 会比较整个工作区，并在 `pending` 时开始记录相关模块。`firstFrameMs` 源自计时差推算。不能只看源码历史、最新 buildId 或一次 JS 心跳就展示“改好了”。正式记录须关联目标版本与实际呈现。
- **独立撤销 T07–T08。** 现有 `liveui/undo {"steps":1}` 按源码历史回退。`liveui/revert` 让指定文件或整个工作区回到工厂基线。它们都可能影响其他能力。新增能力级撤销先比较目标修改和后续变更集，只移除该动作的差量，把独立编辑重放到当前头，重编译并验证两个行为。若文件重叠、反向依赖失效或基线已变，保留线上健康版本并报告冲突。不得以清空工作区、整包重置或回滚数据库来冒充单项撤销。

### 5.3　失败必须落到正确层级

| 失败层 | 判据 | 工程处理与验收措辞 |
|---|---|---|
| 候选未交付 | 按下通过但松手未恢复，或静态检查失败 | 留在 E05。线上版本未动，记录“预演失败” |
| 单页不可用 | 其他 React 根已提交，目标根超时、缺标记、布局没有可见面积或崩溃 | E07 显示原生兜底，保留搜索、系统助手和留下的事。记为“页面降级”。用当前代次重试，过期回调不得覆盖新窗口 |
| 能力语义失败 | 有目标画面，动作探针失败 | 隔离能力版本，恢复旧健康实现并验证。未完成独立回退时明确写“已降级，待恢复” |
| 试运行整包失败 | 热包验签失败、超时未提交、连续早夭 | 交给现有槽管理处理。记录拒绝激活或真实槽回退、隔离原因、恢复版本和可操作性，分别验收 |
| 断网、截断、断电 | 不完整交付或恢复中断 | 保留 last_good 和内置兜底。续传前复查偏移与摘要，重验签后才能激活。恢复时先查外部回执 |

**需要核销的实际差异。** 契约 G3、§4.2、§6 约定整包试运行 3 秒。检查工作树，[HotBundleSlotManager](../../../system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/hotbundle/HotBundleSlotManager.kt#L708) 定义 `COMMIT_TIMEOUT_MS = 1_500L`，[HotBundleWatchdog](../../../system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/hotbundle/HotBundleWatchdog.kt#L22) 默认采用该值，`HotBundleRuntime.kt` 创建实例时未覆盖。现有 Feed 的 `TakuSurfaceBrokerService.kt` 为可见候选设置独立 3 秒超时，`LiveHomeSwitch.kt` 桌面首次就绪等待 8 秒，连续两次超时熔断。三种计时器的起点、对象和后果不同。加载路径实施前应按契约修正并在真机复测。建议桌面新计时从前台、屏幕亮、可见且可绘制时开始，休眠暂停，防止息屏更新造成误判。


## 6　升级、回退和兼容

### 6.1　首次切换不改用户旧布局

| 现有对象 | 转到新桌面 | 回退旧桌面 |
|---|---|---|
| 原生图标、文件夹、小组件 | H `apps/HomeLayoutRepository.kt` 和小组件宿主保留全部位置、排序、隐藏和绑定 ID。F04 从 `AppCatalog` 精确枚举，过滤隐藏与锁定资料 | 继续读取原始布局，不新建小组件实例，不复用旧格位存放事项 |
| Live 桌面布局 | H `livehome/LiveHomeLayoutStore.kt` 保存的 `live_home_layout.json` 独立保留。旧 `home/pager` 不驱动新桌面首开 | 恢复 Live 布局原件。无授权或缺失时展示可用原生桌面并说明 |
| Feed 动态与置顶 | 保留 H `FeedRepository`。旧动态和置顶顺序可从兼容入口查询，满足时效的事项可成为建议。置顶只影响原动态排序 | 继续显示原始动态、置顶及删除事实，不从摘要反推还原 |
| 已固定的 Panel 和可编程副屏 | 以原有稳定 ID、原工作区来源和顺序加入 K01 的兼容分组。能打开原界面的直接进入。源缺失保留说明，不按标题生成替代物。仓库默认注册表为空不代表设备没有个人改动 | 映射只加新表，不删除原文件或注册记录。旧版仍按自己的顺序打开，并保留新履历 |
| 助手与通知 | 保持原主会话、草稿版本、附件引用及正在运行的 turn。既有签名与角色沿用。改版后不再等待桌面双击窗口 | 恢复旧入口行为，保留授权、草稿和任务，不创建平行主会话 |

升级时使用分用户迁移 ID 和源摘要，先扫描再建引用。分批写入影子表，回读 ID、数量、顺序和恢复目标。通过后一次切换展示指针。失败或断电保留旧指针，下次按已确认批次继续。用户正在编辑时不抢前台。旧布局与新事项同时存在，兼容阅读不能隐式同步删除。

### 6.2　代码、构建与发布顺序

一次部署包含不同生命期的产物。宿主变更先走同签名系统组件更新，保留 Android 数据。基础分包、端侧源码 kit 和链接 kit 在设备上必须指向实际生效的同一基线。检查 `liveui/status` 后进一步读取目标文件摘要。旧的个人修订、标签与未发布工作区单独核对。旧工程打开新基线前要证明能保留用户改动。不能仅凭版本号相同认定字节一致。

| 工作包 | 修改范围 | 依赖与并行 | 进入下一步所需证据 |
|---|---|---|---|
| A　冻结数据契约 | 统一 ID、版本、状态、权限、时钟和兼容夹具 | 最先。设计师可同时核对 43 个画面 | 同一事件序列的确定结果、故障码和旧版读取样例 |
| B　事项和授权 | H `focus/` 存储、Provider、来源适配、命令指南 | A 后与 C、D 并行 | 隔离 AVD 双向读写，重放、越权、断电与跨用户隔离记录 |
| C　原生最小桌面 | Home 生命周期、固定底栏、搜索、输入、分享交接、故障兜底 | A 后与 B、D 并行，合流前用契约夹具 | 失去 JS、模型和网络仍可打开系统入口。旧布局可回退 |
| D　可编程表面 | J 单屏子树、保持与恢复、详情和可访问性 | A 后可独立做布局，接 B 和 C 的真实状态后验收 | 正常、空白、异常和编辑中轨迹，真实动作到来源回读 |
| E　验证与版本 | B 目录中的 Broker 变更集、X 目录中的目标就绪、健康指针与差量撤销 | A 后可做故障夹具。改加载路径前先核销看门狗差异 | 另一根已提交、目标仍坏的反例，独立撤一项但保留另一项和新数据 |
| F　联调和分批启用 | 迁移、端上 agy、预装说明、恢复与观测 | B–E 合流。隔离验收后才在授权设备验证 | 同构建盲测、原始耗时、故障回退录像和独立 QA 结论 |

工作包描述工程依赖，各包内部按 G2 拆为可独立审核的微里程碑。正式里程碑编号以执行契约为准。保留原生救援入口，先验证恢复再逐批启用。原生兜底失败、资料串用、未授权执行、数据丢失或输入中断，立即停止扩大范围，保留证据并回到最近健康实现。

## 7　可观测性与交付

- 记录同一 requestId、surfaceId、脱敏 itemId、构建和代次下的 `requestAccepted / durable / published / hostApplied / reload / jsCommit / bound / present / actionVerified / recovered`。只收集状态与时长，不记录正文。对缺失阶段留空，并统计超时和失败。设备端使用同一单调时钟，模型排队和用户等待另列。
- 按[契约 §4.1](../../HOT_RELOAD_EXECUTION_CONTRACT.md)在同一 Pixel 9 上分别报告 Commit、Photon 的 p50/p95 和样本量，每组至少 20 次。另列目标成功交互时间、从用户发完需求算起的端到端时间。目标帧与实际窗口、正确版本和可见内容对应，不能把任一根心跳或空白画面计入。
- 容量规划沿用[下一代方案 §7.2](../next-generation.md)的 W1–W5 建议预算。局部显示更新和提醒求值各自测量，手机端单文件发布另测，不能把不含推理的本地刷新当成用户端生成时间。记录 60 Hz 和 120 Hz 对应的帧周期约 16.7 ms 和 8.3 ms。主线程不做模型、同步目录扫描、数据库提交或整树反序列化。
- 交付前在预装 `system/assistant/assets/skills/taku-open-access/SKILL.md` 与 `haipro-live-os/references/` 登记真实可用的命令、参数、返回值、原生边界和来源缺口。已经停用的入口给出迁移说明。执行权与计划分开，原型按钮不能当作系统权限授予。
- 验收逐项对照[画面定义](frames.psv)与[独立验收清单](acceptance.md)。重点验证在全新宿主之外提出未知需求，手机独立生成、实测、修改、撤销行为，原任务和新业务事实持续存在。一次示范或一张截图不能证明长期自治。
