# Broker 请求与会话的隔离验证

只在新建的可丢弃 AVD 上运行。使用 userdebug、Android 17、user 0、SELinux Enforcing、硬件 GPU、静音和已获授权的开发签名。不要复用有聊天、任务、凭据、同步或已有服务的系统。测试结束删除该临时 AVD。两个探针都是单独的测试 DEX，禁止放入产品 JAR。

## 准备产物

在仓库根运行 `bash system/assistant/build.sh`，再运行 `bash system/assistant/tests/live-broker/build-probes.sh`。后者接受已编好的 `broker-classes.jar` 作为可选参数，输出一个新目录。必须与 `task-broker.jar` 来自同一次编译。先运行 `bash system/assistant/test-agy-acp-host.sh` 和 `bash system/assistant/test-native-turn-skills-host.sh`。

手机端使用与系统平台同签的 TakuAgent Release 测试包，须有已授权的测试信任材料。没有信任时拒绝启用，不可绕过。启动一次宿主并确认 `content call --uri content://org.agentos.agent.systemcode --method list` 返回 enabled 且含 agy.skillHint。由测试操作者在专属 AVD 确认 adbd 为 UID 0。明确指定序列号和 AVD 名，每次输出路径必须是新的。

将本次的 task-broker.jar、probe-dex.jar、session-dex.jar 和 Assistant APK 复制到 AVD 的 `/data/local/tmp/`，最后一个文件名为 `liveos-broker-skills.apk`。四个文件均用 root 持有、0444。比对每份文件的 SHA-256。临时目录以外不得已有 Broker 数据。两个场景按下列顺序进行。

## 先验证输入构造

```sh
runner=system/assistant/tests/live-broker/verify.py
python3 -B "$runner" --serial "$EMULATOR_SERIAL" --avd-name "$EMULATOR_NAME" --disposable --output input.json
```

输入目录必须为空。探针从只读 APK 的 SKILL.md 创建临时目录，用测试线程提供主聊天身份和手选状态。每次都走生产 AgyAcpChat.input、BrokerSkillHint、BrokerProgramClient、隔离解释器与 AgyAcpPrompt.blocks。检查 13 次实际生成的输入块、来源、版本、进程和订阅序号。主动制造一次返回非法技能名的故障。预期自动回到 A，之后能独立撤销、重新绑定和重置。此处订阅在探针进程内。发生失败时保留证据，丢弃克隆，不得用清空槽位伪造首轮成功。

## 再验证正式 Broker 的持续订阅

在同一空白 AVD 安装同签的系统 Assistant。确认用户已解锁、没有 /data/local/agentos、没有同名 socket、没有系统已装的 Taku 服务。仅在这些条件成立时用系统 app_process 和 `CLASSPATH=/data/local/tmp/task-broker.jar` 启动 `org.agentos.lab.TaskBroker`，工作目录参数为 `/system/bin`。独立保持该进程运行，勿使用测试 DEX 启动正式服务。TaskBroker 初始化会调整工作目录的所有权及标签，禁止在已有运行时上手工启动。常规 AVD 无 ROM 的 taku-runtime-start，启动诊断中的 setup failed 必须保留。检查本次进程的 ota/status，再执行下列命令。

```sh
python3 -B "$runner" --subscription --serial "$EMULATOR_SERIAL" --avd-name "$EMULATOR_NAME" --disposable --output subscription.json
```

脚本在本机新建一个无消息的 agy 测试会话，使用 sessions/rename 产生六次实际的元数据变化。客户端检查 peer PID 和 UID，仅建立一次 subscribeSession 连接，不自动重连。要求初始快照加六次改名的事件序号相邻、epoch 不变、进程不变。客户端在事件间独立调用同一个签名函数，检查切换、异常恢复、撤销和 Broker 健康。测试会话留在临时 AVD，随克隆销毁。

这两项分别证明输入构造和实际订阅连续性。验证程序由测试机提交，不调用推理服务，不声称已有真机模型在途请求、完整 ROM 启动、多进程原子提交或性能证据。

## 在三个进程上复核实际目录

另建空白 AVD。只安装同平台签名的 Assistant 和带独立测试信任的 TakuAgent，打开一次 Home 让本地生产者写出 feed.cards。按上一节手工启动正式 JAR。此实验使用原生接口，不需要另外两份探针 DEX。测试前不要运行会创建任务的命令。不要复用有会话、主聊天选择、正式任务或后台数据文件的环境。

```sh
python3 -B system/assistant/tests/live-broker/verify_thread_order.py \
  --serial "$EMULATOR_SERIAL" --avd-name "$EMULATOR_NAME" --disposable --output linked.json
```

脚本创建四个无消息测试会话，只为测试环境设置主聊天。先通过管理接口读取三个会话，分别将两版程序安装到同一签名域。B 在出现第四个会话时返回非法序列。核对两个进程服务的实际输出、原始目录、会话成员与主线、目录使用的版本、自动恢复和撤销。断言进程身份及产物摘要不变。临时测试会话随克隆销毁。

需要单独测试服务退出时再使用新克隆和 `--consumer-restart`。热切换验证结束后该选项会强制停止测试 Assistant，要求 TakuAgent 与 Broker 保持原 PID，旧投影不可见，新的 Assistant 重连后采用相同签名版本，且可正常撤销。这个阶段明确计为进程重启。不得对用户资料、真机或共享实例使用该选项。
