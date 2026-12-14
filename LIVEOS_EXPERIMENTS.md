# LiveOS 复验索引

以下均为实验入口，完成判据见[工程契约](docs/HOT_RELOAD_EXECUTION_CONTRACT.md)。源码与版本随工作区变化。每次测试冻结宿主、资产及指引摘要，先记录原状态，再记录同一用户、同一进程里的真实读回。不关闭网络，模型正常联网。

## 2026-12-14 全系统审计与服务代码

- 路由与镜像。运行 `scripts/haipro live coverage --check --json --paths`。CI 的 `live-os-coverage` 作业列出独立的 Python 回归命令。镜像中的 TakuAgent 来源另用 `python3 image/agent_ui.py check` 核对，不能将新源码与旧 APK 绑定。
- JVM。Android 项目中运行 `./gradlew :taku-agent-bridge:testDebugUnitTest :taku-home:testDebugUnitTest`。重点看 `SystemProgramRaceTest`、`SystemProgramTest`、`HotBundleLiveHardeningTest`、`DataResolutionTest`、`NotificationOrderTest`。覆盖签名、排队取消、旧代快照、过期、迟到回调、交叉故障、撤权、全局恢复。
- 隔离设备。按[测试说明](system/agent-app/modules/taku-agent/tests/systemcode/README.md)先确认可丢弃的专用模拟器身份。通知场景恢复原有监听授权，测试数据场景只替换独占的临时输入。不要在个人设备上执行这些夹具。
- 手机自主编程。按[手机端指引](system/assistant/assets/skills/haipro-live-os/references/system-code.md)对已有的两个有效来源做对照。先检查无相关旧数据，再准备同名测试事实。冻结宿主后由独立 QA 给出自然语言需求。电脑可读回状态、提供正常输入和采证，不得替手机写入解题代码或执行撤销。
- 当次原始记录保存在本机 `out/live-whole-os/`。比较 `service-1.json`、`selected.json`、`refreshed.json`、`reverted.json` 的进程、程序摘要、输入版本和服务实际结果。独立核查 `avd/release-data.json` 与 `avd/release-notifications.json`。历史证据只适用于对应构建。
- 最后一次 Pixel 9 服务级故障演练。固定宿主 SHA-256 `04ee1051a3d4bd6e6318f45915efc89fe77c4a919692e78b9e114b43c17763aa`。依次看 `acceptance/{service-1,A,B,C,reverted,clean}.json` 的 `effective.choices`、`revision`、`process` 与 `rollbacks`。C 是输入更新触发 B 失败后的快照，应与 A 的代码和摘要一致，回退计数增加一次。撤销后应与初始决策一致，清理后临时冲突为空。电脑负责宿主构建、递交测试文本、造数和采证，手机主聊天的 agy 写代码、执行更新并撤销。本轮不计入全系统 G4 或全自主盲测。

## 2026-12-14 按请求执行与 Broker 会话

- 构建、隔离前置条件与两种独立运行路径见 [Broker 复验说明](system/assistant/tests/live-broker/README.md)。运行 `bash system/assistant/test-agy-acp-host.sh`、`bash system/assistant/test-native-turn-skills-host.sh` 和上述 JVM 测试。重点核查 `BrokerInvocationTest` 中 A 的调用跨 B 故障、绑定失败可重试、旧错报与权限变化。
- 本机记录在 `out/live-whole-os/turn/`。以 `a3.json` 核验最终 APK 和 JAR 下的 13 步输入构造。以 `subscription.json` 核对正式 Broker 的 socket 对端 PID、连接进程、订阅 epoch 和连续事件。用 `lifecycle.json`、`data-with-hint.json` 对照另一程序回滚期间的版本及冷启动后的独立撤销。通知回归见 `notifications.json`。早期构建的 a1、a2 仅作过程记录。隔离模拟器已删除，未将本次 APK 或 JAR 安装至 Pixel。

## 2026-12-14 启动身份、跨服务提交与恢复

- [隔离测试说明](system/agent-app/modules/taku-agent/tests/systemcode/README.md) 的 `verify_group.py` 测同进程热切换，`--cold` 另测撤权和冷启动。两次均要求原文件字节不变。主机侧重点检查 `ProjectionGroupTest`、`PreparedOwnersTest`、`SystemProgramRaceTest`、`LiveDataBusTest` 以及 `test-agy-acp-host.sh`、`test-haipro-host.sh` 和 `test-native-turn-skills-host.sh`。
- 本轮原始记录在本机 `out/live-whole-os/w3/`。比较 `link-avd.log`、`link-pixel.log`、`pre-link.log`、`post-link.log` 和 `pixel-inventory.json`。检查实际运行入口和候选 JAR 摘要的区别、原 socket 身份与原服务状态。自检由独立 app_process 调用 OtaSelfTest，不接管正式服务。
- `first.json`、`latest.json` 来自不同阶段的隔离构建。保留 `build2.log` 中首次宿主回归失败及 `cold.json` 的首次冷恢复失败。后者的 `cold-control.json` 对照显示相同的 Feed 内容在重开 Home 后重新写入时间戳，单独拉起服务时保留原时间。修复只针对永久数据镜像，避免影响需要更新时间的普通数据写入。
- 修复后用 `build4.log` 中的同一构建核对 `mirrored.json` 和 `cold2.json`。前者以组内实际顺序和来源复核一次切换，后者记录权限收回、重新连接、进程变化、签名版本与激活代次、撤销和完整文件校验。测试机负责提交验收代码，运行时在手机侧验签、执行、拒绝非法结果、回退和处理撤销。
- 独立执行仓库脚本的 `--cold` 结果见 `recovery.json`。与 `cold-control-after.json` 对照，完整本地文件摘要仍以原始字节计算。测试授权已恢复，系统通知中未能逐条撤销的测试标签随专用 AVD 的删除一并清除，处置记录见 `remove1.log` 与 `remove2.log`。本次没有变更 Pixel 9 通知权限或安装包。

## 2026-12-14 Assistant 目录与 TakuAgent 数据决策

- 在[全新测试 AVD](system/assistant/tests/live-broker/README.md)上执行 `verify_thread_order.py`。先从正式 Broker 创建无消息的会话，原始目录逐行对比，检查主会话未变、成员不变、真实排序和来源同时匹配。桌面是否在同一帧刷新需要独立验证。
- 本机证据在 `out/live-whole-os/bridge/`。首轮 `first.json` 保留读取目录时的 SOURCE_UNAVAILABLE，随后引入只读原生请求。新 JAR 的 `second.json`、`final.json` 均核对实际进程、安装包和目录。旧依赖关系的失效试验失败见 `peer.json` 和 `died.log`。修正后的 `isolated/peer.json` 与新克隆上的 `isolated/replication.json` 分别记录消费者丢失、重连和撤销。
- Pixel 第一套冻结宿主见 `pixel/`。使用主聊天的 `composer/write`、`composer/submit` 提交自然语言输入，依次核对 `A.json`、`B.json`、`recovered.json`、`undo.json`。将目录的 `liveOrder` 与 TakuAgent 的修订和激活标识逐次比对。对照原始目录、两端测试输入和前后代码字节。电脑只提交测试要求、准备并更改临时输入和采证，不代写、代发布或代撤销。宿主安装、整包更新、r8 重新挂接均计为单独的冷路径。手机上的正式 JAR 与模拟器中的候选 JAR 分开记录。
- 修复 provider 依赖后重新冻结 Pixel 宿主。见 `phone-final/` 的 `initial.json`、`on-1.json`、`off-1.json`、`on-2.json`、`off-2.json` 和 `undo.json`。首次安装的规则在没有输入冲突时保持原生行为。仅改变两组临时测试事实，连续两次满足和解除条件。五次列表响应中的版本、激活编号和原进程一致，最后一次解除输入时规则仍激活。另行提交撤销需求，核查 `active=false`、源码为空、实际目录无自定义回执。不要把排队回执当成完成，需比对同一请求的任务执行记录、agy 活动和服务实际结果。没有采集推理服务内部的网络证据。
- 隔离环境的首次失败包含真实 Assistant 文件路径不可用和 provider 死亡导致的连带进程退出。正式 JAR 使用 `bash system/assistant/test-native-routing-host.sh` 和 `bash system/assistant/test-agent-view-routing-host.sh` 验证路径与投影，Assistant 使用 `bash system/assistant/test-agent-gateway-host.sh` 和 `bash system/assistant/test-live-program-client-host.sh` 验证协议、权限、输入与限时。设备回执见 `verify_thread_order.py --consumer-restart` 的独立报告。

## 2026-12-14 正式包的动态服务、事件投递与主聊天

运行路径和进度以 [工程契约 §8](docs/HOT_RELOAD_EXECUTION_CONTRACT.md#8-全系统-100-热重载) 为准。设备侧协议见 [预装 Agent 说明](system/assistant/assets/skills/haipro-live-os/references/system-code.md#phone-created-services-and-runtime-policy)。

- 对照 `SystemCodeProvider` 的调用者校验、`SystemPrograms` 的目标选择和 `LiveServices`。注册名以 `service.` 开头的函数表达式，经现有 `SystemProgram`、`RegionSlots`、`HotBundleSlotManager`、隔离 Hermes 路径发布。冷启动只从受信的最后有效版本发现服务。检查 `services.recoveryRequired`，无法确认订阅目录时拒绝向不完整的目录投递。代码和 SQLite 状态分别存储。同名服务重建会接续保留的状态。
- 测试先记录两个独立服务的完整 revision。让上游发出事件，下游计数，然后只给下游发布声明合法但运行时返回非法状态的程序。首次执行必须失败，读取双方状态均无新计数，等下游回到原版本且 ready 后重试一次。查看有效调用的 steps 和 routes。验证运行时调度时，仅发布 `runtime.dispatch`，只过滤专用测试事件。检查目标确实未执行、两端 revision 不变。撤销后再核对投递。事务仅覆盖单条 JS 事件树的状态，不对超时重试承诺幂等。
- 主聊天实验先检查没有进行中的任务、未提交的草稿或显式风格覆盖。记录 Agent、Assistant、Broker 进程和包摘要，固定宿主。通过主聊天发布 `agy.context`，只对随后指定的测试语句选择不同风格。对照 `readTaskDetail.liveAgyContext`、原请求和该任务开始后 `harness/read` 中 planned 与 confirmed 的匹配记录。只保存风格、摘要与实际发送路径，不记录原始环境、账号或其他对话。若没有送达回执则保留未验证标记。撤销后在相同触发条件下另发测试请求，验证恢复原行为。
- 本地复验记录目录为 `out/live-whole-os/integrated`。运行 `python3 out/live-whole-os/integrated/verify.py` 只检查本地证据。实际安装首个宿主会重启进程，须单独备份并核对已安装版本、桌面工作区、历史与每个已有程序的状态；未挂载时为空的默认值需通过原始程序挂载后核对。不要把首次升级或重新部署全量热包计入局部切换。

## 2026-12-14 隔离 Android 17 的普通方法替换

- 本轮固定 AVD 镜像、真实 framework.jar 和 services.jar、初始 APK、对象与离线工具后抽题。原始冻结清单为 `out/live-whole-os/unreserved/FROZEN.sha256`。先复核同目录 `qa/BLIND.sha256` 和 `qa/blind-question.md`，执行 `python3 out/live-whole-os/unreserved/verify.py`。直接读取旧调用栈及请求结果，不用工具自行给出的状态代替消费者返回值。
- 生产源码位置与实际发行方法签名必须分别核对。类池只覆盖 Size、RollingBuffer、History 三个类。Size 来自测试进程使用的启动类，另两类与其滤波消费者来自 AVD 中 services.jar 的 DEX，在测试包类加载器内运行。只限普通 UID 调试实验。没有在 system_server 上附加调试工具或修改系统镜像。
- 同一类撤销需要由当前头版本和各方法的前驱生成新组合。用[离线工具](tooling/live-methods/README.md)复核，重载方法按完整描述符区分。该步骤和冻结时的受限版工具进行了六次逐字节结果比对。原始设备记录、已知时序题、首轮随机题和追加的同类测试分开记账。
