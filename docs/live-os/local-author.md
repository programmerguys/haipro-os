# 从日常对话到设备内改写

这是隔离模拟器上的实验运行时。用户在日常聊天入口描述变化，模型选择源码和编辑内容。手机本地搜索、读取、编译、校验、签名和热加载。模型可以提交 TypeScript 或 TSX，包含新的模块。界面可见性和后续交互需要另外验证。验收依据见[执行契约](../HOT_RELOAD_EXECUTION_CONTRACT.md#8-下一代-liveos-的实施与验收)，具体记录见[实验](../../LIVEOS_EXPERIMENTS.md)。

## 范围与安全

只在无账号、无个人数据、禁网、无声的专用 stock AOSP 模拟器启用。测试使用 API 37 arm64、8 GiB、6 核、host GPU、`-no-audio -no-window -no-snapshot`、主用户已解锁，adbd root，SELinux Enforcing。不要在日用手机、真实账户或生产 ROM 启用。公开开发签名仅供开发。模型在本实验中由 root Broker 启动。校验摘要、限定输入与命令、无网络接口、单任务独立进程和内存内草稿均不能隔离恶意代码的全部影响。开放生成的代码在宿主已有权限内运行。真实使用前还需独立低权限推理进程、生成代码的权限边界、差异检查和意图确认机制，避免普通问答触发改写。

- 不改变系统引擎选项。`agy` 未安装、会话没有绑定到其他后端，且显式启用实验参数时，符合要求的主用户文本请求才会走 `liveos-local`。测试环境专用于改写，不能作为日常聊天后端。
- Assistant 捕获提交者与当时的有效权限，绑定会话版本、Broker 生命周期及请求原文。Broker 确认队列状态并独占领取。撤权后再授权不能让旧请求复活。取消和发布并发时先读活动版本。已经交给宿主的版本必须按正常回执和历史处理。
- 工具只接受结构化源码操作。单回合上限为 16 次模型动作、12 次修改、8 个文件、10 分钟。模型上下文 8192 tokens，过长时只缩短对话历史。发布前检查活动版本、历史头、工作区与预演摘要。源码变更不会自动撤销业务操作。
- 仅在前台 Agent 界面，从真实控件中提取少量静态标识候选，在已准备的源码中匹配位置。跳过歧义、动态或不匹配的标识。匹配用于导航。仍要读源码、核对编辑前的唯一片段并通过预演。模型拿不到界面层级、其他对话或输入框文本作为导航提示。会话内的后续改写可参考上一次提交的文件路径，重启后不保留此提示。
- 先后匹配真实宿主的 `delivered`、`committed` 和源码。`targetEvidence` 只说明前后对照在当前界面新观察到匹配的控件文字或无障碍描述。检测不到时返回未知或未证实。动作效果、状态保存、跨进程恢复需要独立证据。

## 预演、修改和撤回

启动方式应用于单用户离线实验。Agent 仍从普通输入框接到请求。若明确提到先前生成且唯一匹配的界面文字，Broker 可向模型提供已部署的完整单行片段。仅应用模型指定的字面替换，替换范围局限在该片段内。没有唯一命中时仍能搜索、读取和编写任意新逻辑。每一次都重新读取完整文件并复核摘要。代码片段或编译信息不能自行授予写权限。

私有预演将候选叠加到既有源码快照。编译在临时目录进行，未确认的版本不写回编辑树、不签发。解析新增模块在编译后的依赖关系。缺少已安装模块到新增模块的依赖路径时，返回 `LIVE_AUTHOR_UNREFERENCED_MODULE`，要求连接到现有入口。静态依赖仍可能对应从未运行的分支。

本轮开发包还支持[端内单文件类型检查](../../flavors/haipro/liveos/typecheck/README.md)。示例启用了 `-Dhaipro.liveui.checkTypes=1`，此时需将下表中的检查器放在同一个私有目录。它分别分析预演快照中的原文件和候选文件，阻止新引入的 TS2304、TS2339、TS2551、TS2552、TS2448、TS7022。LiveOS 还会检查 JSX `on[A-Z]` 事件处理函数内直接调用从 React 导入的 Hook（内部诊断 90001，`LIVE_UI_HOOK_IN_HANDLER`）。间接调用、自定义 Hook 和真实交互效果仍需另外验证。输入是数据，文件系统是内存映射。未配置该参数的旧实验不会获得此项保护。`typeCheckEnabled` 和 `typeCheckSha256` 仅反映声明的配置与期望摘要，任务记录里的实际检查、结果与有效版本才是执行证据。

出现可定位的错误时，仅允许重写上次的修改或放弃。若模型截断了既有控件，保留原标签和处理器，修复范围限定在新增的兄弟节点。修复稿再次试编译。确认发布时用相同的工作区和计划摘要重验。当错误位于回调且外层结构未变时，可把修复限定到该函数体内。检查器只返回同文件用法的行号和回调范围，Broker 再从已核对的源码中提取只读示例。修复结果必须通过独立的语法树范围核验。协议细节见[类型检查器说明](../../flavors/haipro/liveos/typecheck/README.md)。发生撤权、版本冲突或不确定的投递回执时，检查 `liveui/history`、`liveui/status` 和 `livecap/runtime` 后再决定下一步。草稿和已发送消息不随代码回滚。

## 从手机当前界面选择入口

开启配套检查器和隔离测试后，设备端模型可以先看当前可见控件中哪些事件有可编辑的同步无参函数体。界面采集只传静态标识，不传屏幕文字或输入内容。Broker 在锁内核对当前生效版本和干净工作区，之后由语法树确认控件、事件与源码范围，提供可选的图标名及附近表单的绑定路径。静态分析不足以证明任意动态生成的 ID 在运行时都唯一。

模型可以选择目标、展开普通源码探索或放弃。若选中目标，只允许一个经核对的函数体替换，必须通过[当前回合的原生手机工具](phone-proposals.md)完成预演、隔离测试和确认发布。发布时必须重新匹配最初工作区、候选源码和计划摘要。失败、超时或撤销授权不会从其他通道重新投递。普通探索和既有的精确追问路径仍有各自的覆盖边界，不能用某一个路径的证据代表其他路径。

## 生成和修复回调

仅在首次语法树检查已识别箭头函数体时，模型可以直接返回一个 JavaScript 块或 `SKIP`。这样可以保留真实的换行、引号和正则转义。普通编辑、测试和发布仍使用结构化命令。已有声明、后续读取的成员和消费计算结果的调用均只作提示，不授予新的编辑范围。提示来自当前源码的符号绑定和未变化的整行，不含场景实现。

当检查器确认函数体内直接调用外层函数，且不消费其返回值时，可给出 `effectCalls`。测试模型负责准备合成输入、原有父对象和预期结果，隔离环境在已确认的对象路径上安装记录器。`observed.<末段名>` 初始为空数组，调用后保存最近一次的实参。路径冲突、原型字段和无法核验的回执按失败处理。没有识别到路径时仍可由模型自行提供纯 JavaScript 测试。

有记录器时，系统在另一个隔离进程里预先运行准备代码并核对初始断言严格为假。出现 `invalid_fixture` 后不触发候选函数，也不让模型据此改动它。预检不能判断样本的数值是否合法，也不能证明人类需求与模型预期一致。

若通过预检后隔离测试的断言不成立或回调抛错，模型可在同一范围再修复一次。设备不接受模型替换测试，重新核验新代码后直接重放同一组准备代码和断言。两次记录中的 `fixtureSha256` 必须一致，`probeSha256` 绑定当次完整输入，`bodySha256` 绑定当次函数体。超时、二次失败、范围变化和证据不符均停止发布。

排查时，在私有任务记录中对比 `diagnosticKind`、`diagnosticSha256`、`problemLine`、`problemColumn` 与函数体的行数、字节数和摘要。历史回合中被提前拒绝的重复生成可能不在 `steps` 中。以 `timings.calls` 中的 `runner.elapsed_ms` 汇总推理耗时，另报 `timings.elapsedMs` 整体时长，自动重放不增加模型调用。

## 在隔离进程中测试回调

[可选的设备端测试程序](../../flavors/haipro/liveos/probe/README.md)仅供无账号、离线的 ARM64 AOSP 模拟器。先按说明安装，再给下方 Broker 增加 `-Dhaipro.liveui.probeSha256=<已安装 LiveProbe.apk 的 SHA-256>`，并保留 `-Dhaipro.liveui.checkTypes=1`。`liveui/status` 返回 `localAuthor.callbackTestConfigured`、`callbackProbeSha256`。两者只描述配置。

在此模式中，经过语法树核对的同步无参箭头函数体修复稿须先通过隔离测试。手机模型提供合成输入及断言，Broker 直接截取已核验的函数体。Hermes 分开执行准备、断言、调用和再次断言。还会新建纯 JS 运行时，用空函数复核相同的断言不会自行变成真。只认摘要匹配的隔离进程回执。通过后仍需明确发布并核对原计划。缺少证据时保留当前版本。

普通首稿、函数体范围外的改动没有此项覆盖。真实控件、真实闭包、用户数据和系统服务均不在合成环境中。异步或带参数的回调暂不支持，包含 TS 或 JSX 语法的函数体可能无法直接运行。用户入口仍须另行验收。

## 准备一次新的实验

先按[安装基线](installed-base.md)和[推理程序说明](../../flavors/haipro/liveos/inference/README.md)构建。安装对应的 TakuAgent、AgentOSAssistant 和 TakuNotebook 开发 APK。勿替换带有用户数据或既有热槽的宿主。先核对测试实例的名称和序列号，所有命令都指向这一实例。不要把下列设备目录复制回 Git。

| 文件 | 校验值或要求 |
|---|---|
| [模型权重](https://huggingface.co/unsloth/Qwen3-4B-Instruct-2507-GGUF/blob/a06e946bb6b655725eafa393f4a9745d460374c9/Qwen3-4B-Instruct-2507-Q4_K_M.gguf) | 2,497,281,120 字节，SHA-256 `3605803b982cb64aead44f6c1b2ae36e3acdb41d8e46c8a94c6533bc4c67e597` |
| ARMv8.2-A 版本 | SHA-256 `7218bb9ce3f46110f192286c08e44a6d07ee973b46d6c47e52cd99b61cb80aa7`，CPU 具备 dotprod、FP16 |
| 通用 ARM64 版本 | SHA-256 `201e35b09531db38aa2bcfeb876037f7691c366433201e761d514ce4642740b3` |
| 类型检查器 | `/data/liveos-author/checker`，0500，SHA-256 `e9175708ef9cb5faf9bf8a1138bd13cc5b12cbf736273b0ddcd0a92b95cb1827`，随包保留许可和声明 |
| 程序和模型 | `/data/liveos-author` 由 root 独占，0700。内部 `runner` 为 0500，`model.gguf` 为 0400，常规文件，无链接。以对应的经核验摘要启动。构建不匹配时停下核实构建工具与源材料 |

权重单独取得并校验，不随源码或交付包分发。部署前在主机计算文件摘要，部署后再从模拟器回读核对。实验不使用外部模型账号、镜像中的令牌或代理。禁用测试实例的数据和 Wi-Fi，禁用其虚拟以太网，检查不存在对外默认路由。保留主机、用户设备和其他模拟器的设置。

Stock AOSP 没有 Taku 的共享任务目录规则。仅当 `ro.hardware=ranchu` 且不存在 `/system_ext/bin/taku-runtime-start`，可在首次启动队列前于 `/data/user/0/org.agentos.assistant/files/live-author-avd` 新建 `runtime/tasks` 和空文件 `use-private-queue`。每级新目录 0700，标记 0400，属主和组均为 system。先确认应用私有 files 目录存在、该实验目录不存在。不要在使用中的队列上切换。正式系统仍使用原共享目录。

将本次未压缩、对齐的 Broker JAR 放在新的只读路径。示例沿用本次实验的名字。先核对 AVD 和摘要，随后仅在该 AVD 的 root shell 中运行以下前台服务。

```sh
CLASSPATH=/data/local/tmp/live-base-final3.jar app_process \
  -Dhaipro.liveui.localAuthor=1 -Dhaipro.liveui.checkTypes=1 \
  -Dhaipro.liveui.runnerSha256=7218bb9ce3f46110f192286c08e44a6d07ee973b46d6c47e52cd99b61cb80aa7 \
  /system/bin --nice-name=live-factory-broker org.agentos.lab.TaskBroker
```

另一个终端先通过 `liveui/status` 确认 Broker 已能应答，再启动聊天。首次源码操作可按[预装文档](../../system/assistant/assets/skills/haipro-live-os/references/liveui.md)自举。若已有热版本，先核对 `livecap/runtime`。若宿主在 Broker 就绪前已运行内置包且返回 `LIVE_BASE_HOST_UNTRUSTED`，不得降低信任条件。保留证据，在确认无未保存工作后重新启动测试应用，重新核对版本。手动启动不计作自动恢复。

## 独立复验

从四个原始构建产物生成一个 SHA-256 清单。保存运行实例上的相同清单及预检输出。构建和安装必须来自同一批次。

```sh
shasum -a 256 system/agent-app/out/liveos/TakuAgent.apk \
  system/assistant/out/AgentOSAssistant.apk system/assistant/out/task-broker.jar \
  system/notebook/out/TakuNotebook.apk > artifacts.sha256
python3 -B flavors/haipro/liveos/acceptance/autonomy.py --local-author \
  --serial emulator-5694 --avd LiveOS_Joined \
  --broker-jar /data/local/tmp/live-base-final3.jar --artifacts artifacts.sha256
```

预检只读。另行检查 checker 文件及运行记录，预检不会替代这一步。它核对磁盘文件、活动 Broker 进程映射、两个推理文件、工具状态和当前修订。压缩 DEX 的匿名映射不予签收。冷启动后的 `runtimeReportedVerified=false` 表示当前进程还未在建立推理会话时通过文件检查。`configurationChecksSatisfied=true` 不能证明自主创造。仅提交新的自然语言请求，保留原始失败记录。使用任务的实际 runtime、编译与加载回执、源码差异、操作前后画面和权威数据分别判定。不要留存或上传任务目录、用户内容、签名材料或模型私有输入。停止实验时退出这一台模拟器，保留测试数据。
