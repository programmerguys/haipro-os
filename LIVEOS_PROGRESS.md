# LiveOS 研发进度

当前工作分支 `feat/liveos-autonomy`，起点为 `integration/live-next@4b0f1578`。[验收状态以执行契约为准](docs/HOT_RELOAD_EXECUTION_CONTRACT.md#8-下一代-liveos-的实施与验收)。以下为工作导航，合并及独立 QA 以各 PR 状态页为准。

## 本轮最重要的发现

[Dev1 离线基线](docs/live-os/installed-base.md) 已在隔离 AOSP 设备上跑通。受信 Agent 可以从已安装 APK 提取同一版本的源码和工具，设备本地编译、签发、切换、验证并撤销一项改动。没有新增配置面板。现有聊天快捷操作热切后可点击，应用重启后修改仍在，撤销后未发草稿仍在。[冷启动复验](evidence/live-os/autonomy/dev1/cold-start.json)中先打开桌面、后启动 Broker，未重新启动应用即可恢复此前活动版本。见[实验与失败记录](LIVEOS_EXPERIMENTS.md)。

[Dev1 配置检查](evidence/live-os/autonomy/dev1/cold-preflight.json)记录的是当时缺模型的脚本集成。之后在另一台无账号、禁网的 AOSP 模拟器上增加[实验运行时](docs/live-os/local-author.md)。Dev2 首次让普通主聊天的自然语言请求经过真实本地模型，由设备自行查找、改写、编译和热加载。先[改文字](evidence/live-os/autonomy/dev2/first.json)，再[根据追问读取当前日期](evidence/live-os/autonomy/dev2/followup.json)。已独立核对[源码差异](evidence/live-os/autonomy/dev2/source.json)和[重启后的草稿](evidence/live-os/autonomy/dev2/initial/reopen.json)。仅在开发镜像显式启用，尚无生产隔离、通用日常问答路由和完整 ROM 自启的证据。没有启用新面板。

[独立 QA 提出的开发诊断题](evidence/live-os/autonomy/dev2/candidate/diagnostic.json)要求生成一个有条件可见、仅修改本地草稿的交互。初次失败后原题只作回归。最后一次已能定位源码并写入候选修改，仍未修好[编译错误](evidence/live-os/autonomy/dev2/repair/retry.json)，没有产生可用的交互。旧封存题未提交。正式盲测需重新冻结、独立出题和验收。

| 方向 | 可复用的已有能力 | 下一条需要证伪的假设 |
|---|---|---|
| 通用创造 | 普通主聊天可自主定位文字并生成日期逻辑，可从当前控件定位源码 | 能否在新任务中同时满足交互、反例和无副作用 |
| 性能 | 有本机推理与投递分项记录，存在重复检索与失败重试 | 同一效果能否减少推理步骤，分别测出提交、上屏和首次可交互 |
| 连续性 | [撤销时焦点与草稿仍在，恢复时触发输入保护](evidence/live-os/autonomy/dev2/repair/restore.json) | 跨界面重载中有无草稿、候选、输入焦点或运行任务丢失 |
| 全域性 | 有桌面、应用、策略及系统壳路径 | 哪些真实系统入口依然必须为单个需求改宿主 |
| 手机自主 | 本地模型可自行组合源码操作，检测未通过时保留原版本 | 能否在授权的日常系统中自主纠正编译与交互失败 |
| 可逆性 | 设备撤销、修复丢失工具和按摘要重建历史已有实测 | 修改 A 后再生成 B，能否只撤销 A 且保持 B 及用户事实 |

## 八项既有实现的取舍

- [N1](docs/live-os/status/N1.md) 的有效回执与场景原子性、[N3](docs/live-os/status/N3.md) 的局部视图、[N4](docs/live-os/status/N4.md) 的连续性和 [N5](docs/live-os/status/N5.md) 的决策回放值得保留。目标级呈现证据仍需独立采集。
- [N2](docs/live-os/status/N2.md) 的对象身份和 [N7](docs/live-os/status/N7.md) 的历史保护可用于源码修改。现有声明式能力仅识别有限对象和步骤，不能限制 Agent 创建新代码。
- [N6](docs/live-os/status/N6.md) 的 Edit 面板、[N8](docs/live-os/status/N8.md) 的固定比较与引用路径只作为已知功能回归。已有入口尚未移除。后续拿掉对该入口的依赖，直接从日常对话提交需求。不给面板增加新模板以完成盲测。

## 下一轮入口

1. 优先解决编译失败后反复搜索的问题。给模型保留有界的失败片段和原始上下文，要求基于上一份候选修复或明确放弃。让手机自己识别预期变化和不可触碰的副作用。验证推理与生成代码的低权限边界，区分日常问答和改写。禁止复制个人设备凭据。
2. 核对源代码版本历史能否只撤掉一个能力。重点用两个独立改动先后落到同一源码文件的反例，防止一次撤销令后来的有效改动丢失。
3. 为独立题固定实际运行的 Broker、活动槽、工具包、现有扩展与 ROM，验证完整性和授权，再由独立 QA 另行出题。任何新增能力都应从原有系统入口验收。
4. 在适合实测且可保留热槽和用户数据的环境，补齐连续输入、系统组件、音频、Pixel 9 双口径基准、四类故障和七天日用。开发包不得直接覆盖现用手机。
