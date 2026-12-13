# 在日常聊天中私下预演源码修改

普通手机 Agent 的 `taku_phone.live_ui` 和开发模拟器的本地模型分开运行。前者通过现有手机工具通道接收模型生成的修改，不要求安装本地权重，不会启动第二个推理会话。用法、字段和错误见[预装说明](../../system/assistant/assets/skills/haipro-live-os/references/liveui.md#turn-bound-proposals)。工具没有用户界面。已有 `content call` 接口继续使用原有权限和状态，仍是查询历史及撤销的入口。

## 事务和权限

1. 工具跟随手机会话的写入策略。只读时整组拒绝，询问模式走已有审批，普通应用不能通过此工具传入其他会话或回合。MCP 调用沿用进入队列时绑定的授权。取消、权限变化或回合结束撤销待处理工作。
2. 通过 `status`、`search` 和 `slice` 查看当前组件。已有文件必须用整文件 SHA-256 与不重叠的唯一字面替换。新文件需声明 `absent` 并与现有入口连通。预演最多 8 个文件。当前工作区若有未发布的改动，拒绝接管。
3. 一个回合只保留一个待发布提案，最多同时 8 个。提案存于 Broker 内存，10 分钟后过期，进程重启不恢复。仅摘要绑定当前调用者、工作区、工具链、温更新目标和已生效版本。模型不能提供调用者、工作区印章或计划外代码。
4. `publish` 只取当前回合、匹配 ID 及计划摘要的私有提案，消费一次。锁内重做预演，核对摘要，然后走既有签名及 A/B 加载。交接前取消要恢复所有原文件。工作线程即使已被中断，恢复过程也在原锁保护下完成。交接后不能假定失败或重复投递，必须先查看实际版本。
5. 没有检查器时只报告编译。已配置时按需核对检查器文件并报告实际检查的 TS/TSX 文件数。若明确要求测试而设备未配置隔离运行环境，直接拒绝。仅针对某个文件的一次同步无参回调替换提供隔离测试，使用合成输入，检查真实界面仍需单独进行。
6. 有效测试执行失败后，固定本回合该文件同一基线的替换锚点、准备代码、断言及实际测试环境摘要。再次修改候选允许改实现，删掉或改写测试会被拒绝。凭据过期或丢弃不抹掉这些失败摘要。基线变化、会话权限撤销、回合结束和进程重启是不同的边界。独立的 `liveui/apply` 等旧命令没有改用此协议。

## 隔离复验

使用单独、无账号、禁网、静音、已初始化的模拟器。保持 SELinux Enforcing。不得在已有用户任务的设备上启动 QA 入口。先运行以下主机验收。

```sh
bash system/assistant/test-liveos-liveui-host.sh
bash system/assistant/test-native-routing-host.sh
bash system/assistant/test-agent-view-routing-host.sh
```

设备回归使用[预演驱动](../../flavors/haipro/liveos/probe/tests/PhoneProposalTest.java)和[从历史记录取测试输入的脚本](../../flavors/haipro/liveos/probe/tests/prepare-proposal.py)。驱动仅用于隔离 QA。它直接调用生产提案实现，不通过在线模型、真实用户账号或授权卡。驱动没有发布调用。类型错误、原始错误断言与单独的文本断言是三个对照。即使文本通过，也不认可原始需求，立即丢弃提案。

使用[隔离测试构建说明](../../flavors/haipro/liveos/probe/README.md)中的同一 JDK、SDK、签名主机、工具包和检查器。先运行 `bash system/assistant/build.sh`。将 `PhoneProposalTest.java` 单独编译为辅助 DEX，不能将它加入 Broker 正式构建。用 `python3 -B flavors/haipro/liveos/probe/tests/prepare-proposal.py` 生成标准输入，用独立的只读文件名推送匹配的 Broker 与辅助 DEX。在该模拟器没有其他 Broker 运行时，以以下形式在 AVD 上执行，先核对各文件的实际摘要。

```sh
CLASSPATH="$BROKER:$TEST_DEX" app_process -Dhaipro.liveui.checkTypes=1 \
  -Dhaipro.liveui.probeSha256="$PROBE_SHA256" /system/bin \
  --nice-name=live-factory-broker org.agentos.lab.PhoneProposalTest
```

使用 `adb -s "$SERIAL" shell -T` 转发上述脚本生成的标准输入。另一个终端在相同隔离设备启动已有空白测试会话，从经过系统授权的 `liveui/bootstrap` 取得当前宿主证明。驱动等待就绪最多 180 秒，读取标记为 `PROPOSAL_QA` 的单行结果，复查有效版本和工作区。只结束此次 QA 实例，保留数据。设备实测结果与未覆盖范围见[实验记录](../../LIVEOS_EXPERIMENTS.md#dev8-agent)。
