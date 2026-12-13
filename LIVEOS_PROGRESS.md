# LiveOS 研发进度

本轮工作分支 `feat/liveos-agy-hour` 从 `feat/liveos-autonomy@ba44da31` 分出，原起点为 `integration/live-next@4b0f1578`。[验收状态以执行契约为准](docs/HOT_RELOAD_EXECUTION_CONTRACT.md#8-下一代-liveos-的实施与验收)。以下为工作导航，合并及独立 QA 以各 PR 状态页为准。

## 最新增量

[主聊天与 agy 实验](evidence/live-os/autonomy/agy-hour/README.md)在隔离模拟器中跑通两次代码变更、界面操作和撤销。第二次跨切换保留输入，键盘展开时遇到约 37 秒的输入保护等待。当前还依赖 Mac 已登录的 agy、独立测试适配层和外部界面核验。下一次应在获准的 Pixel 9 复验原生 agy 工具调用和输入连续性，保留组合输入保护。未更改 G4 验收结论。

## Dev8 回顾

[Dev8](LIVEOS_EXPERIMENTS.md#dev8-agent) 把私有预演接入日常 Agent 已有的手机工具通道。可按当前会话授权查阅源码、预演多文件修改、测试适用的回调、丢弃或明确发布。见[工具说明和复验步骤](docs/live-os/phone-proposals.md)。设备上已确认[工具注册和拒绝无回合调用](evidence/live-os/autonomy/dev8/pinned/schema.json)，以及[在关闭本地模型时核验测试、拒绝替换原断言](evidence/live-os/autonomy/dev8/pinned/android-proposal.json)。

此次 Android 运行走测试驱动，未调用日常聊天模型或发布候选。下一步优先验证已授权的真实主聊天回合能否自主选中工具，完成预演、发布、真实操作与撤销。生产默认仅编译，单文件诊断与隔离回调仍需已配置的开发模拟器。两种本地模型的主机对照不足以支持更换默认模型。

## Dev7 回顾

[Dev7](LIVEOS_EXPERIMENTS.md#dev7-bodies) 在隔离设备的主聊天中从首次编译失败走到了模型自写测试。修复稿通过语法、类型和回调范围检查。首轮出现[合成环境错误](evidence/live-os/autonomy/dev7/reproduced.json)，第二轮通过准备检查，断言失败。两次都没有发布。

[同一输入的独立诊断](evidence/live-os/autonomy/dev7/observed/isolated.json)显示替换文本正确、光标位置错误，模型写的预期文本也错了。下一项优先区分测试样本错误和业务代码错误，验证跨多个输入的保持条件与交互结果，再核对真实入口。最终包已验证[记录器拒绝篡改](evidence/live-os/autonomy/dev7/verified/observer.json)。未验证正式盲测或端到端提速。

## Dev6 回顾

[Dev6 隔离交互实验](LIVEOS_EXPERIMENTS.md#dev6-isolation)在离线 AOSP 模拟器上，让手机模型自己为已有的函数体生成测试。相同断言能[区分历史错误与修复版本](evidence/live-os/autonomy/dev6/verified/paired.json)。它只核对合成状态变化。两次自然语言改写复杂交互仍在编译阶段失败，未发布，也未能证明自主创造、测试和投递的全流程。

优先解决模型在诊断后重复生成错误代码的问题。保留第一次失败的可复验上下文、衡量是否有新信息，再决定下一次修复的范围。同步无参回调之外还需验证事件参数、首次提交和真实 UI 行为。

## Dev5 回顾

[Dev5 设备回归](LIVEOS_EXPERIMENTS.md#dev5-callback)让模型看到原函数体和真实调用示例，编译器限定修复范围。设备曾发布一份点击后崩溃的版本，经[人工撤销](evidence/live-os/autonomy/dev5/checked/rollback.json)恢复。加入事件内 Hook 诊断和 TS2552 后，[相同错误稿在发布前被拦截](evidence/live-os/autonomy/dev5/guard/turn.json)，[原版本继续运行](evidence/live-os/autonomy/dev5/guard/state.json)。随后修复发生语法错误，光标和选区要求仍未通过。

下一轮应先在隔离副本中触发修改的事件，核对状态变化与原有工作，再决定是否转入用户会话。真实设备、三轮独立盲测和同效果端到端性能仍须验收。

## Dev4 回顾

[两轮 Android 回归](LIVEOS_EXPERIMENTS.md#dev4-hints)都保住了当前版本。排序后，[类型检查器](evidence/live-os/autonomy/dev4/android-worker-replay.json)能找到原先遗漏的合法回调，但两次由模型生成的修复稿摘要完全相同，均未通过。这促成了 Dev5 对真实调用示例和函数体的分析。Dev3 本地归档仍对应 `8236130c`，不含此增量。

## Dev3 交付位置

[实验记录](LIVEOS_EXPERIMENTS.md#dev3)和[本地运行方法](docs/live-os/local-author.md)对应本地开发分支。此次改进使用日常主聊天入口，未增加 Edit 面板。既有开发入口仍在历史分支代码中。

- **可用的已知题**。设备自主处理语法错误、插入新交互、试编译并明确发布。独立测试发现制表符误改。原样追问后，设备在一个已核对的控件内完成三处字面替换。实际点按、删除、仅制表符、混合内容和多行草稿均有对照证据。参见[交互首版](evidence/live-os/autonomy/dev3/checked/turn.json)、[追问](evidence/live-os/autonomy/dev3/focus/turn.json)和[混合输入](evidence/live-os/autonomy/dev3/focus/mixed-verify.json)。
- **需要继续突破的能力**。[冻结后独立开发诊断](evidence/live-os/autonomy/dev3/integrated/interactions.json)的两题均未通过。第一题修改了加号，但丢失光标和选区语义。第二题生成了金额计算模块，但使用入口没有显示结果。已撤销这两项试验版本。后续增加的端内类型检查和新模块依赖检查属于新的候选，不能把失败重记为通过。
- **工作连续性**。[草稿专项验收](evidence/live-os/autonomy/dev3-draft/avd.json)覆盖清空、替换、过期写入拒绝和受保护恢复。4 次进程重启后，权威值与界面一致。发送保留与多入口冲突有主机回归，仍需完整设备验证。

## 既有基线

[Dev1 离线基线](docs/live-os/installed-base.md) 已在隔离 AOSP 设备上跑通。受信 Agent 可以从已安装 APK 提取同一版本的源码和工具，设备本地编译、签发、切换、验证并撤销一项改动。没有新增配置面板。现有聊天快捷操作热切后可点击，应用重启后修改仍在，撤销后未发草稿仍在。[冷启动复验](evidence/live-os/autonomy/dev1/cold-start.json)中先打开桌面、后启动 Broker，未重新启动应用即可恢复此前活动版本。见[实验与失败记录](LIVEOS_EXPERIMENTS.md)。

[Dev1 配置检查](evidence/live-os/autonomy/dev1/cold-preflight.json)记录的是当时缺模型的脚本集成。之后在另一台无账号、禁网的 AOSP 模拟器上增加[实验运行时](docs/live-os/local-author.md)。Dev2 首次让普通主聊天的自然语言请求经过真实本地模型，由设备自行查找、改写、编译和热加载。先[改文字](evidence/live-os/autonomy/dev2/first.json)，再[根据追问读取当前日期](evidence/live-os/autonomy/dev2/followup.json)。已独立核对[源码差异](evidence/live-os/autonomy/dev2/source.json)和[重启后的草稿](evidence/live-os/autonomy/dev2/initial/reopen.json)。仅在开发镜像显式启用，尚无生产隔离、通用日常问答路由和完整 ROM 自启的证据。没有启用新面板。

[独立 QA 提出的开发诊断题](evidence/live-os/autonomy/dev2/candidate/diagnostic.json)要求生成一个有条件可见、仅修改本地草稿的交互。初次失败后原题只作回归。Dev2 结束时已经能定位源码并写入候选修改，当时仍未修好[编译错误](evidence/live-os/autonomy/dev2/repair/retry.json)，没有产生可用的交互。旧封存题未提交。正式盲测需重新冻结、独立出题和验收。

| 方向 | 可复用的已有能力 | 下一条需要证伪的假设 |
|---|---|---|
| 通用创造 | 已验证生成、纠错、继续改写和真实控件交互 | 能否在新任务中同时满足交互、反例和无副作用 |
| 性能 | 具名控件追问有两步生效样本，模型推理仍占主要时间 | 同一效果能否减少推理步骤，分别测出提交、上屏和首次可交互 |
| 连续性 | [撤销时焦点与草稿仍在，恢复时触发输入保护](evidence/live-os/autonomy/dev2/repair/restore.json) | 跨界面重载中有无草稿、候选、输入焦点或运行任务丢失 |
| 全域性 | 有桌面、应用、策略及系统壳路径 | 哪些真实系统入口依然必须为单个需求改宿主 |
| 手机自主 | 本地模型可自行组合源码操作，检测未通过时保留原版本 | 能否在授权的日常系统中自主纠正编译与交互失败 |
| 可逆性 | 设备撤销、修复丢失工具和按摘要重建历史已有实测 | 修改 A 后再生成 B，能否只撤销 A 且保持 B 及用户事实 |

## 八项既有实现的取舍

- [N1](docs/live-os/status/N1.md) 的有效回执与场景原子性、[N3](docs/live-os/status/N3.md) 的局部视图、[N4](docs/live-os/status/N4.md) 的连续性和 [N5](docs/live-os/status/N5.md) 的决策回放值得保留。目标级呈现证据仍需独立采集。
- [N2](docs/live-os/status/N2.md) 的对象身份和 [N7](docs/live-os/status/N7.md) 的历史保护可用于源码修改。现有声明式能力仅识别有限对象和步骤，不能限制 Agent 创建新代码。
- [N6](docs/live-os/status/N6.md) 的 Edit 面板、[N8](docs/live-os/status/N8.md) 的固定比较与引用路径只作为已知功能回归。已有入口尚未移除。后续拿掉对该入口的依赖，直接从日常对话提交需求。不给面板增加新模板以完成盲测。

## 下一轮入口

1. 让手机在修改前读到真实状态类型和可用动作，在发布后用独立反例验证行为。对选择范围、焦点、金额计算等未通过的诊断保留原始失败。下一次验收重新冻结，并更换题目。
2. 核对源代码版本历史能否只撤掉一个能力。重点用两个独立改动先后落到同一源码文件的反例，防止一次撤销令后来的有效改动丢失。
3. 为独立题固定实际运行的 Broker、活动槽、工具包、现有扩展与 ROM，验证完整性和授权，再由独立 QA 另行出题。任何新增能力都应从原有系统入口验收。
4. 在适合实测且可保留热槽和用户数据的环境，补齐连续输入、系统组件、音频、Pixel 9 双口径基准、四类故障和七天日用。开发包不得直接覆盖现用手机。
