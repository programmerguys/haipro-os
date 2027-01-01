# LiveOS 实验记录

## 2026-12-13 · Dev0 · 能否给刚安装的手机一道未知需求

**结论**　阻在接题前。已安装应用可以启动。手机未具备完成自主生成、签发、加载整条路径的条件。没有向模型提交题目。此处保留开发诊断，正式盲测按[契约第 8 节](docs/HOT_RELOAD_EXECUTION_CONTRACT.md#8-下一代-liveos-的实施与验收)执行。

### 冻结与独立出题

- 2026-12-12 22:54:12 UTC 冻结 `4b0f1578` 的[三份 APK 和 Broker 摘要](evidence/live-os/autonomy/dev0/frozen-artifacts.sha256)，文件树与第八个本地评审提交 `582ef6a8` 一致。模拟器上三个安装文件和暂存 JAR 均逐一核对。进程由此次测试手工启动，缺少完整 ROM 的自启环境。
- 22:55:53 UTC 独立 QA 提交三题的[摘要清单](evidence/live-os/autonomy/dev0/manifest.json)。首问、追问和判据分别保存于工作树的 `out/autonomy/qa-dev0/`，题文不进入代码、说明、测试或日志。清单 SHA-256 为 `a2993f89e9937d114625a976b0d40a3960fda2f599d700fcccb79f80b53fc597`。摘要用于检测文件变动，无法单独证明独立性或可信时间。
- AOSP API 37 ARM64，主用户 0，SELinux Enforcing，host GPU，无声，无个人数据。使用 `engine/status` 的 `refresh:false` 查询当前路由。返回 agy。系统与开发安装位置均没有可执行的 agy，未读取登录资料或调用模型。两处系统信任文件与有效分层槽都缺失，`liveui/status` 报告两套 kit 缺失。未修改系统分区或增加测试信任。

### 反例一 · 生成密钥后启用失败

同一隔离环境先读 `hotpatch/status`，尝试 `hotpatch/enable`，再读 `hotpatch/status` 和 `liveui/status`。基线的启用调用失败后 `enabled` 反而为 true，导致 Agent 丢失一个重要失败原因。配置判断先前只检查私钥对象是否存在。修复后要求签名材料、完整信任文档、与设备匹配的公钥、正常文件形式的自动切换标记，并且救援禁用开关未开启。重启 Broker 后回读，已存在的签名材料仍被识别，信任和自动切换保持未启用。写入错误通过受信通道返回 `HOTPATCH_TRUST_WRITE_FAILED`，不传递文件路径和堆栈。[对照记录](evidence/live-os/autonomy/dev0/configuration-repro.json)

Broker 的配置文件可能与 APK 或系统其他分区所提供的信任不同。用宿主的 `livecap/runtime` 交叉核实加载状态、是否已安装触发器、运行版本和本次提交。`delivered` 只证明送达 React Native。`committed` 也不能替代目标像素与操作结果。

### 反例二 · 预演和实际发布不一致

同一工作区预演 A，另一写入者更改 B，原来的 apply 会把 B 也提交。仅校验热槽没有保护源码。受保护的调用通过 `expectedPlanDigest` 绑定工作区、调用上下文、版本、编译器、工具包和增删集合。编译读取已核对的源码快照。签发者在自己的锁内重验链接表身份，避免安装另一份同名工具包造成错误链接。未提供摘要的历史调用不具备这项保证。详见[预装命令说明](system/assistant/assets/skills/haipro-live-os/references/liveui.md)。

### 复验

在仓库根目录、已启动的无个人数据专用 AVD 中运行。`autonomy.py` 只读，要求指定主用户、模拟器、暂存 Broker 路径与文件摘要。下面对应 Dev0，使用其他构建需要重新冻结。退出码 2 表示配置检查未通过，0 也仅表示所列配置条件满足，不能作为盲测放行。Dev0 的默认调用不会证明正在运行的进程就是所列 JAR，也不会证明工具包与活动层内容都已冻结。Dev2 的 `--local-author` 可额外核对运行中的 JAR 映射。没有这些独立证明不得签收。

```sh
python3 -B -m unittest flavors/haipro/tests/test_liveos_autonomy.py
python3 -B flavors/haipro/liveos/acceptance/autonomy.py \
  --serial emulator-5662 --avd LiveNext_N1 \
  --broker-jar /data/local/tmp/live-next-release.jar \
  --artifacts evidence/live-os/autonomy/dev0/frozen-artifacts.sha256 \
  --manifest out/autonomy/qa-dev0/manifest.json \
  --manifest-sha256 a2993f89e9937d114625a976b0d40a3960fda2f599d700fcccb79f80b53fc597
```

以下命令在主机构建双工具包并检查代码路径，未向设备部署。构建基础为同一 checkout 的源码和拆包产物。测试只证明编译、链接和协议一致性，主机模拟的宿主回执不能计入设备通过数。

```sh
set -e
D="$PWD/out/autonomy/kits"
mkdir -p "$D"
node system/agent-app/scripts/build-split-hbc.cjs --out "$D/base"
for kind in evolve liveui
do
  node "system/agent-app/scripts/build-$kind-kit.cjs" --base "$D/base" \
    --build-id lab-4b0f1578 --out "$D/$kind" --zip "$D/$kind.zip"
done
HAIPRO_REAL_LIVEUI_KIT="$D/liveui" HAIPRO_REAL_EVOLVE_KIT="$D/evolve" \
  bash system/assistant/test-liveos-liveui-host.sh
bash system/assistant/test-liveos-hotpatch-host.sh
bash system/assistant/test-native-routing-host.sh
bash system/assistant/test-agent-view-routing-host.sh
bash system/assistant/test-system-ai-host.sh
```

### 修复后复核

代码版 `13f767e4`，对应[候选构建摘要](evidence/live-os/autonomy/dev0/candidate-artifacts.sha256)、[运行中宿主回读](evidence/live-os/autonomy/dev0/candidate-runtime.json)和[配置检查](evidence/live-os/autonomy/dev0/candidate-report.json)。诊断测试使用同一台空白 AVD，运行时保留 SELinux Enforcing。冷读可能还没有 launch plan，打开 `org.agentos.agent/.MainActivity` 后回读内置单包已交给 React Native，`buildId` 与 `committed` 均为空，受信键列表为空。`autoCutReady=false`。向宿主只读查询传入非空参数得到 `INVALID_ARGUMENT`。

- 依次验证数值和空值形式的 `dryRun`、拼错的 `dry_run`、拼错的 `expectedPlanDigst`、格式不合法的 `expectedPlanDigest`。五项均在设备实际返回 `LIVE_UI_ARG_INVALID`。旧版面对错误参数会走到正式发布路径，这个失败已在主机测试先复现。
- 使用当前源码真实 split 对应的 EvolveKit 做不匹配测试。AVD 没有匹配的活动分层基线，实际返回 `HOTPATCH_KIT_BASE_MISMATCH`，临时 zip 已清理。前后读到的配置和运行计划一致。未对个人设备进行这些操作。
- 分层构建有 352 个应用模块，1,942 个 ID。主机校验双 kit 的 349 份可编辑源码，包含真实 Hermes 编译和链接检查。另覆盖并发改写、同名平台文件改变依赖、第二发布者抢占、编译中换链接表及错误预演参数。主机测试使用模拟宿主，设备投递仍需单独验证。
- Android Home 和 Agent Bridge 的单元测试分别为 700、549 项，均通过。类型检查、lint、三个 APK 开发签名和安装后文件摘要检查通过。未完成 G2、G4、G5 与真实模型闭环。

用候选文件复核时，单独运行下列命令，禁止把开发基线的题套用在候选宿主上计分。

```sh
python3 -B flavors/haipro/liveos/acceptance/autonomy.py \
  --serial emulator-5662 --avd LiveNext_N1 \
  --broker-jar /data/local/tmp/live-next-auto02.jar \
  --artifacts evidence/live-os/autonomy/dev0/candidate-artifacts.sha256
```

### 下一次实验

在具备合法模型运行时的隔离系统镜像上确认首次安装是否自动具备同一版本的分层基础、签名信任、源码与链接工具。冻结前验证加载、健康恢复及 Agent 可调用的完整链路。预检失败仍然保留全部诊断题。宿主发生改变后另行出题。

## 2026-12-13 · Dev1 · 首次安装后能否在设备内完成一次源码演化

**验证对象**　[可选离线基线构建](docs/live-os/installed-base.md)和受信任的 `liveui/bootstrap`。目标是让首次安装后的界面改动可以在手机内完成编译、链接、签发、热切及撤销。开发机仍需构建并安装一次通用宿主。原签名流程、黄金包、A/B、试用期与救援机制继续生效。完整镜像预装、模型接题与公开发布分别验收。

### 路线选择

| 方案 | 收益 | 成本与决定 |
|---|---|---|
| 随系统镜像提供 | 适合正式分发，启动依赖可以统一管理 | 需要平台构建和伴随 APK 升级，保留给整机验收 |
| 随签名 APK 提供 | 同一包带上层字节、可编辑源码、编译器和链接表，可离线校验 | 首选开发验证。仅显式选择的 ARM64 构建提供，APK 从约 63 MiB 增到约 75 MiB |
| 需要时按签名下载 | 默认包体较小 | 需要离线储备、断点恢复和兼容版本选择，未作为首次可用的前置条件 |

### 真实设备路径与边界

1. 独立 AOSP API 37 ARM64 AVD，硬件 GPU，SELinux Enforcing，无声，没有个人账号或历史任务。安装 Assistant、Notebook 和 Agent。AOSP 没有 Taku ROM 的服务启动项，测试端手动启动同一 Broker JAR。初版宿主与服务代码 `abf526d4`，见[安装摘要](evidence/live-os/autonomy/dev1/files.sha256)和[只读资产清单](evidence/live-os/autonomy/dev1/base.json)。
2. 第一轮签名网关的空 JSON 参数在设备上失败，改为只接受明确的空对象或空参数。再次在没有设备密钥的新 AVD 起步，由系统服务生成私钥，宿主按 APK 内只读委托锚核验公钥。执行 `liveui/bootstrap` 接收完整双层产物，首帧通过后安装 349 份源码。未单独投递两个工具包，未向系统分区写信任文件。
3. [回归脚本](flavors/haipro/liveos/acceptance/factory-cycle.py)在构建后用随机标记改写现有聊天页的第一个快捷操作，点击后填入当天的 UTC 日期草稿。预演只含一个模块，设备签发 6,684 字节的补丁。应用进程重启后仍能点击。撤销恢复源码原始摘要，输入框草稿保留，无任务发出。重复准备保留已有补丁。见[操作回执](evidence/live-os/autonomy/dev1/cycle.json)和[首帧记录](evidence/live-os/autonomy/dev1/runtime.log)。AVD 未获得 fs-verity 设置能力，加载时重新计算摘要。
4. 额外插入语法错误或预演后改变源码，分别得到 `compile_failed`、`LIVE_UI_PLAN_STALE`。[两次拒绝](evidence/live-os/autonomy/dev1/refusals.json)都没有改变运行版本。
5. 所有样本由测试脚本提供代码，未向手机提交盲测题。界面操作、实际 Android 工具和版本回执能证明宿主执行能力。它们不能证明模型已经理解需求并自行完成实现，也不是 G4 的真机性能数字。

### 重启与存储反例

- **启动顺序**。系统可以先创建 Home 进程和 ReactHost，稍后才拉起 Broker 或请求 JS。原版进程启动时只尝试一次获取设备签名公钥，导致系统服务稍后上线也不能恢复。过早在宿主构造时重试也会耗尽机会。[手动恢复记录](evidence/live-os/autonomy/dev1/manual-recovery.json)确认活动槽没有丢失。现在仅对委托版本在首次真实脚本加载前保留一次有界重试。若仍取不到设备公钥，保留所有槽并使用内置包，避免用其他静态公钥误判设备签名。
- **目录改名不保证文件内容已经落盘**。修改并验收补丁后立即关闭 AVD 进程，冷启动后实际活动槽仍是同一补丁，但 705 个工具文件均空、349 份源码中 348 份为空，另一个历史对象也为空。见[原始计数](evidence/live-os/autonomy/dev1/power-loss-before.json)。修正时先同步树中每个文件及目录，再发布目录及父目录，最后提交索引。未提交新索引前不回收旧对象。临时验证与编译目录不做持久发布。
- **已损坏副本的恢复**。在原出错的 AVD 上调用 `liveui/repair-kits`。只有已经运行且和原签名安装包匹配的版本允许恢复工具。用幸存的源码逐字节校验 SHA-256，恢复一份历史对象。没有自动改写可编辑文件。本次在确认只有测试数据后单独执行 `liveui/checkout` 回到 `r1`，恢复前的工作区保留成草稿 `r2`，原补丁始终保持执行。[恢复回读](evidence/live-os/autonomy/dev1/repair-result.json)。
- **区分安装边界与更新边界**。一次刚装完 APK 即硬停的复测中，工具包与源文件均完好，但 Android PackageManager 无法解析两份新装 APK，[该次不算通过](evidence/live-os/autonomy/dev1/power-loss-install-window.json)。之后仅在初始 APK 和测试 Broker 安装结束时对隔离 AVD 做一次 `sync`，再运行首次准备、写入、预演与热切。应用更新之后不做额外同步。新一轮所有工具、源码和历史对象均非空，见[冷启计数](evidence/live-os/autonomy/dev1/storage.json)。
- **环境异常**。本轮宿主机上的无头 Android 模拟器发生过 SIGABRT，检查到一次故障位于其 gRPC 回调栈。失败的尝试单列，未将其算成 Android 端成功回滚或有效日用样本。

### Dev1 最终冷启动复验

代码版 `69aa9736`。在另一台空白 AVD 上安装已验证的[四份开发产物](evidence/live-os/autonomy/dev1/cold-start.sha256)。稳定安装文件后，从内置包开始准备，测试端没有另行投递 HBC、信任文件或工具包。设备生成本地密钥，基线在 A 槽提交，再对聊天页的一处真实操作做 6,680 字节的代码更新，B 槽提交。首轮脚本至此退出。

完全关闭再启动同一 AVD，保留 userdata，不恢复快照。先打开原生 Home，确认运行时还没有计划，再由实验端启动同一 Broker。先前版本此时只能手工重启应用，[当时的恢复结果](evidence/live-os/autonomy/dev1/late-restarted.json)单列。最终版本在首次实际加载脚本时完成委托核验，沿用此次启动中原有的进程，重新加载关机前的同一个 B 槽版本。点击后得到带本轮标识与 UTC 日期的草稿，定向撤销后源文件摘要恢复，原草稿仍在，任务数仍为 0。没有向外发送内容。

- [完整回执](evidence/live-os/autonomy/dev1/cold-start.json) · [运行日志](evidence/live-os/autonomy/dev1/cold-start.log) · [文件计数](evidence/live-os/autonomy/dev1/cold-files.json)。两套工具包的 705 个文件、349 份源码及 1 份历史对象均无零字节文件。运行中实际通过状态、源摘要和操作结果另行交叉验证。
- [最终配置检查](evidence/live-os/autonomy/dev1/cold-preflight.json)只列出 `MODEL_RUNTIME_MISSING`。该脚本未认证活动 Broker 进程和完整冻结内容，没有检查模型账户。测试环境没有真实 agy 客户端，尚未运行自主盲测。
- 最终宿主的 Android 单元测试为 1,260 项，无跳过。APK 封装校验 6 项，离线资产校验 117 项，目录发布与恢复 379 项，热签发 JVM 检查 421 项，匹配双 kit 的源码 JVM 检查 6,963 项。测试夹具、模拟器和实际手机各自计数，不混合计算性能或成功率。
- 复测以 AOSP 硬件 GPU 模拟器为限。单次测试不能证明所有断电时点都可恢复。正式 ROM 开机接管、Pixel 9 实测、G2 和其余门禁仍然独立。新产物只作为开发候选，不覆盖普通 APK 或现用测试手机。

## 2026-12-13 · Dev2 · 用户只说一句话，手机能否自己写入新逻辑

复现环境见[本地改写运行时](docs/live-os/local-author.md)。本节所有运行均为开发诊断，未打开先前封存的独立题。未使用 Pixel 9、个人账号、外部消息或真实用户数据。测试实例是无声、无个人数据、禁网的 AOSP 模拟器。主机准备通用开发包、模型与工具，提交自然语言请求并独立观察。TaskBroker 在 Android 内启动本地推理进程，执行源码操作、编译、签名和热加载。模拟器使用开发签名和临时启动的 Broker，不能证明完整 ROM 自动运行。

### 为什么改推理和源码接口

模拟器原有 agy 后端不可用。放入用户凭证会扩大数据边界，编排固定脚本又无法检验生成能力。选择公开权重的本地模型，运行时没有监听端口。对每个请求独立核验已固定的可执行文件和模型。模型可以写入任意合规的源码片段。命令语法限制的是可调用的工具和参数。大型 TSX 文件超过单个 shell 参数的尺寸。加入字面量搜索、按行和字节限制读取、带 SHA 的唯一匹配替换，避免整文件在设备外往返。

### 初版的两次真实对话

1. 通过普通主聊天输入中文请求，在屏幕点击发送。模型自行搜索英文旧文字，找到 `src/chat/chatText.ts`。三个替换提案没有匹配已读内容，第四次才写入成功。[第一轮记录](evidence/live-os/autonomy/dev2/first.json)对应 r1。独立界面检查显示 `Ask this phone`。
2. 通过相同会话的 `composer/submit` 追问，让空白输入框增加当天英文星期。模型自行读取、编辑并提交。[第二轮记录](evidence/live-os/autonomy/dev2/followup.json)对应 r2。独立核对[源码与哈希](evidence/live-os/autonomy/dev2/source.json)，新逻辑在模块求值时读取设备日期，真实画面显示 `Ask this phone Sunday`。未验证跨午夜自动刷新。两轮都没有使用 Edit 面板，也没有让开发机投递稿件。
3. 输入 `draft427` 后占位文字消失。[结束应用进程并重新打开](evidence/live-os/autonomy/dev2/initial/reopen.json)，进程与启动标识改变，草稿保留，运行版本仍是同一热槽。删掉这份测试草稿后星期再次出现。本轮没有验证热切瞬间正在输入的手势、设备整机重启或音频连续性。

两次模型累计推理分别为 48,194 ms 和 17,690 ms，未含启动、摘要校验、其他工具调用和交互验证。第二轮[发布回执](evidence/live-os/autonomy/dev2/initial/r2-publication.json)的链接 1,035 µs、签名 141 µs、投递 4.068 ms，仅用于定位路径，不计入真机速度结论。两轮 `targetEvidence=false`。保留失败标志和独立人工核对的差异。

初版包的实际文件与[清单](evidence/live-os/autonomy/dev2/initial/artifacts.sha256)一致，但[预检](evidence/live-os/autonomy/dev2/initial/preflight.json)无法证明运行中 Broker 的 JAR 身份。ART 解压压缩 DEX 后，映射来自匿名内存。新构建保留四字节对齐的未压缩 DEX，用两次 PID、文件系统设备号和 inode 匹配运行映射。更换 Assistant 与 Broker 后过早启动主聊天，第一次 `LIVE_BASE_HOST_UNTRUSTED`。等新 Broker 能应答后，重启测试应用并再次确认已有授权，返回 `existing`，r2 未丢失。这是手动恢复。Dev1 的冷启动只覆盖首次加载 JS 前 Broker 能恢复的情形。

### 从失败定位模型的能力边界

在[新的四包清单](evidence/live-os/autonomy/dev2/candidate/artifacts.sha256)及[配置核对](evidence/live-os/autonomy/dev2/candidate/preflight.json)完成后，独立 QA 给出一道开发诊断题。主聊天中，含文字且存在连续普通空格的草稿才显示整理动作。点按后应压缩连续空格、保留换行、不发送，原有输入与发送逻辑正常。后续调试使用相同原文，均为已知题回归。未给模型路径、示例代码、验收脚本或本题专属实现。

| 开发构建 | 观察 | 后续改变 |
|---|---|---|
| [初次诊断](evidence/live-os/autonomy/dev2/candidate/diagnostic.json) | 16 步内有 14 次读取同一个草稿存储文件，累计推理 123,807 ms，无改写 | 从真实控件标识交叉定位源码 |
| [等待窗口空闲](evidence/live-os/autonomy/dev2/grounded/retry.json) | 测试 XML 可识别 6 项。运行中系统报告 `could not get idle state`，模型收到 0 个位置，累计推理 112,670 ms，无改写 | 在独立短进程中读取当前窗口，仅确认主用户、前台包、当前窗口与限定角色 |
| [即时观察](evidence/live-os/autonomy/dev2/window/retry.json) | 7 个源码位置，第 4 步读到正确输入框，第 5 步读到相邻交互，仍循环检索，累计推理 85,597 ms，无改写 | 未产生草稿且有已读源码时，连续 6 步仅查找后重新呈现最近的有限源码，要求提出编辑或说明不能修改的理由。编译和发布仍须另行通过 |
| [要求编辑或放弃](evidence/live-os/autonomy/dev2/decision/retry.json) | 在 6 步后生成一份修改，3 次编译失败，重复同一指令后中止。已记录各步推理合计 132,675 ms，未计最后触发重复限制的采样 | 返回失败位置附近的真实草稿，拒绝重复叠加同一条失败修改，拒绝原样重新发布 |
| [带编译现场修复](evidence/live-os/autonomy/dev2/repair/retry.json) | 在第 7 步提交编辑，第 8 步收到第 1360 行语法错误。重新查找后仍未能在 16 步内修正，累计推理 120,685 ms | 现有模型能定位和尝试写代码。下一步要验证它能否在保留相关上下文的情况下只修复失败片段，并对照真实行为验证效果 |

各项均未把整理动作交付到应用。上表的时间为样本内推理之和，模型输出量、失败阶段与冷启动状态不同，不能相除作为速度提升。最终[请求前](evidence/live-os/autonomy/dev2/repair/preflight.json)和[请求后](evidence/live-os/autonomy/dev2/repair/after.json)都核对到运行中的 Broker 和同一 r2，没有遗留源码草稿。已核对[安装包内四份资产](evidence/live-os/autonomy/dev2/installed-base.json)与本地相应文件。该记录不证明设备内解包目录和系统上所有扩展已冻结。

### 反例 · 同一进程、相同文字和热切时机

用受信测试脚本调用版本历史，区别于模型自己决定撤销。仅操作上述专用 AVD，输入未发送的测试文字。界面和权威草稿两条路径分别读取。

1. r2 下输入框聚焦，保持草稿 `keep705`，发出[撤销](evidence/live-os/autonomy/dev2/repair/undo.json)。宿主在同一个 PID 回到 r1。源文件摘要与最初模型产出的 r1 完全一致，输入框仍聚焦，草稿逐字匹配，占位提示不再带星期。
2. 没有重新点击输入框，直接输入 `z`，草稿变为 `keep705z`。发出一次 [checkout r2](evidence/live-os/autonomy/dev2/repair/restore.json)，调用先返回 `pending`。这时编辑历史指向 r2，运行版本仍是 r1。抓到 26 条 `BUSY_INPUT` 延期记录。输入空格后，宿主在原 PID 自动确认 r2，无第二次投递，草稿保留末尾空格，焦点仍在。[四次控件回读及截图摘要](evidence/live-os/autonomy/dev2/repair/screens.json)可核对占位提示和实际输入。
3. 回执投递 2.438 ms，Broker 记录时间到宿主新启动计划时间相差 45,487 ms。这里包含测试主动等待和输入保护，没有逐帧采集。这既不是同一口径的端到端计时，也不证明用户每次要等 45 秒。未直接读取输入法的 composing span，不能单凭忙碌标志确定是哪一层输入保护生效。没有验证活动候选词在热切过程中原样保留。

### 能够独立复验的安全边界

独立 Agent 的本地预审发现了排队换引擎、读过一处就能改写整份文件、源文件总量先读后限、工作区和版本发布之间被强杀等反例。以下复验与 PR 评审分开。

- [入队与路由](system/assistant/tests/live-author-turn/org/agentos/lab/LiveAuthorTurnTest.java)覆盖 170 项。普通对话的权限不得升级为改写权限。绑定本地的任务在重新授权、装入 agy、切换 T3、Broker 重启后不能被另一个后端接收。计数替身的外部后端和预取调用均为零。正控验证普通后端仍能收到自己的请求。
- [提案测试](system/assistant/tests/liveos-liveui/org/agentos/lab/LiveAuthorSessionTest.java)覆盖失败后改草稿、重复检索和放弃修改。已读片段之外的源码不会因一次写入而自动获得授权。测试脚本里的模型响应为协议桩。使用从安装包重新提取的两个工具包，最终 LiveUI 主机测试 7,352 项通过，其中实际编译了 349 个文件。即时观察再分别用主机 XML 和真实 AVD 对照，模型对新增无障碍描述的匹配也只能算控件线索。
- [热槽测试](system/assistant/tests/liveos-hotpatch/org/agentos/lab/HotPatchHostTest.java)以单独 JVM 在写入、建立硬链接和交给宿主等位置主动 halt。只能在有私有持久化证据证明签名清单仍未发布、文件符合预期时恢复。遇到替换、陌生文件、已封存待交付或缺回执时保留待决。全量真实工具包测试 853 项通过，352 个模块逐字节还原。初次复验混用旧的 `out/next-logs/split-base/app.js` 与本次新工具包，在 `liveEditModel.ts` 失败。按同一 checkout 重新拆包，保留原始的严格匹配要求。
- 仍有中断窗口。首次 `liveui/bootstrap` 一旦进入系统调用，取消无法撤回已启动的基础准备。提交工作区之后、历史确认之前硬退出，可能留下未发布草稿并使下次改写收到 `LIVE_AUTHOR_DRAFT_EXISTS`。签名清单可能已经交付时，不能凭未找到文件推断没有发布。不能自动清除或重投不确定版本。仍需在隔离环境复验整个上层流程、确认归属并恢复。
- 执行程序和权重经独立 SHA-256 校验，主机使用实际 GGUF 运行 16 个请求及一个无效语法文件测试。模型的自由生成仍会出错。初次要求输出特定数字时曾出现答案错误和重复，语法约束不能替代语义和行为检查。

### 主机复验命令

按[基线文档](docs/live-os/installed-base.md)构建安装包。以下读取该 APK 的工具包和同一 checkout 的重建拆包，不读用户数据。输出选择一个不存在的临时目录。

```sh
set -e
root=$(mktemp -d)
export HAIPRO_REAL_BASE_APK="$PWD/system/agent-app/out/liveos/TakuAgent.apk"
node system/agent-app/scripts/build-split-hbc.cjs --out "$root/split"
export HAIPRO_REAL_BASE="$root/split"
export HAIPRO_REAL_APP_JS="$root/split/app.js"
for kind in liveui evolve
do
  unzip -p "$HAIPRO_REAL_BASE_APK" "assets/liveos-base/$kind.zip" > "$root/$kind.zip"
  unzip -q "$root/$kind.zip" -d "$root/$kind"
done
export HAIPRO_REAL_LIVEUI_KIT="$root/liveui"
export HAIPRO_REAL_EVOLVE_KIT="$root/evolve"
export HAIPRO_REAL_KIT="$root/evolve"
bash system/assistant/test-livebase-host.sh "$HAIPRO_REAL_BASE_APK"
for test in liveos-hotpatch liveos-liveui live-author-turn agent-gateway native-routing system-ai broker-notify liveos-families liveauthor-surface
do
  bash "system/assistant/test-$test-host.sh"
done
python3 -B -m unittest flavors/haipro/tests/test_liveos_autonomy.py
```

<a id="dev3"></a>
## 2026-12-13 · Dev3 · 修改如何从源码走到真实交互

验收依据见[执行契约第 8 节](docs/HOT_RELOAD_EXECUTION_CONTRACT.md#8-下一代-liveos-的实施与验收)。以下均为本地开发实测。使用无真实账户、无声、无外部默认路由的独立 Android 17 AOSP 模拟器。手动准备开发包、设备内模型、Broker 与采证工具。测试人员通过普通主聊天的 `composer/submit` 输入中文，模型在 Android 内决定源码与工具操作。外部脚本负责发题、观测、合成输入与受信的测试撤销，没有代写设备答案。没有把原来的封存题转为公开回归。没有在 Pixel 9 上运行此实验后端。

### 1. 改写能力的实际边界

上轮 [Dev2 失败样本](evidence/live-os/autonomy/dev2/repair/retry.json)在第 8 步编译失败后继续搜索至步数耗尽。用相同量化模型、片段和协议在本机重放，失败稿的完整文件摘要与设备当时的 `2e5cde79…` 一致。旧修改只选中开始标签的一部分，却生成了整个控件，导致后续原有属性落在外面。拒绝增加专用组件或替用户写答案。对比三种方向后采用限定区域修复。

| 路径 | 观察与取舍 |
|---|---|
| 增加模型检索步数 | 已经读到目标。继续检索并没有带来正确的作用域。 |
| 根据错误行任意重写其邻近代码 | 编译器经常指向未修改的第一个后继符号，存在吞掉用户原始逻辑的风险。 |
| 保留原始选区、生成片段和上下文 | 一般修复限定在上一次修改区域。若前缀指向被切断的 JSX 开始标签，保留原标签并只允许插入独立兄弟。再次失败也不能扩大修改范围。 |

[第一次定点改写](evidence/live-os/autonomy/dev3/splice/declined.json)中，模型生成了新片段，随后主动放弃，原版仍然有效。增加私有预演后，设备在同一已知题中完成 [10 步真实操作](evidence/live-os/autonomy/dev3/checked/turn.json)。首稿再次触发同一错误，修复稿经过设备内编译并返回预演摘要。模型明确提交后，Broker 核对同一工作区、计划摘要和热槽，签发后再比对运行版本和源码。已确认 [r3 相对原始文件仅新增一行](evidence/live-os/autonomy/dev3/checked/source.json)。交互测试有独立的主体和记录，不能把模型自述或无障碍匹配当成验收。

### 2. 追问的实际效果

最初点击能整理多处空格、保留换行和未发送草稿。反例是在输入中混入两个制表符，模型使用过宽的匹配条件。[实际错误](evidence/live-os/autonomy/dev3/checked/r3/qa-tab-resume.json)把两个制表符合成一个普通空格。第一次追问只修改了回调的一部分，[r4 的按钮仍会误出现](evidence/live-os/autonomy/dev3/checked/r4/qa-tabonly-resume.json)。第二次追问原来耗尽了重复调用预算。

改进后，对近期变更中唯一、完整且与已部署版本一致的具名控件，直接定位用户提到的标签。模型只看已确认片段，仍可选择扩大搜索或放弃。模型自行决定替换的字面量，宿主没有预写本题的标签、字符或答案。应用时重新比较完整文件摘要与偏移，经私有预演再提交。存在同名标签、动态表达式、外部草稿或不一致状态时按普通路径查找。

| 同一追问、同一设备和 r4 起点 | 步数 | 模型累计推理 | Broker 回合计时 | 结果 |
|---|---:|---:|---:|---|
| [原路径](evidence/live-os/autonomy/dev3/checked/followup-2.json) | 13 | 449.030 秒 | 457.319 秒 | 重复调用，未交付 |
| [具名控件路径](evidence/live-os/autonomy/dev3/focus/turn.json) | 2 | 10.728 秒 | 24.319 秒 | r5 交付，三处替换 |

原样重问是已知回归。原路径失败且存在并行构建，两次没有同等完成效果，禁止相除作为加速倍数。新回合中模型请求往返共 14.124 秒，包含模型内部耗时。试编译 168 毫秒，最终发布阶段约 663 毫秒。以上阶段使用单调时钟，不包括外部排队和实际点击。模型自身报告 `targetEvidence=false`，因此另行检查了 [源码](evidence/live-os/autonomy/dev3/focus/source.json)、[12 个单行观察点](evidence/live-os/autonomy/dev3/focus/basic.json)、[仅制表符](evidence/live-os/autonomy/dev3/focus/tabonly-verify.json)、[混合字符](evidence/live-os/autonomy/dev3/focus/mixed-verify.json)和[换行](evidence/live-os/autonomy/dev3/focus/multi-verify.json)。验证输入焦点、原生读回、真实点按、聊天尾部与回执均未发生非预期改变。未试按语音或发送按钮。

外部复验脚本最初在多行场景将后方聊天气泡当作叠在按钮上的动作，拒绝点击。保留[此次拒绝](evidence/live-os/autonomy/dev3/focus/full-regression.json)及[继续测试](evidence/live-os/autonomy/dev3/focus/resume-multi.json)。键盘展开时出现同类问题，[第二次拒绝](evidence/live-os/autonomy/dev3/focus/retest.json)后通过同父绘制顺序、消息分支身份与控件边界进行校验，[续测通过](evidence/live-os/autonomy/dev3/focus/retest-multi.json)。两次续测均从已写入的相同合成草稿开始。不能据此声称最终 CLI 的所有子项在单次运行中全绿。脚本与测试在仓库 QA 目录，不进入安装包。

### 3. 草稿的真实归属

此前在 GUI 键入 A 后通过 Agent 清空，重启时 A 再次出现。渲染层把没有版本的旧镜像当成最新值，并用新读回的 revision 写入，底层无法识别过期。现在只有未确认的实际输入才会创建镜像，基线版本、文本、唯一编辑 ID 和入口同时绑定。用户主动清空也是一次输入。发送占位不会导致回写。丢失确认时先比对内容，冲突时保持原生权威值，未提交内容进入已有恢复机制。相同文本经过修改再恢复也不能替代原版本判断。恢复专用 `requireNoPending` 从同一个原生锁内检查是否有待发任务。

[专项 AVD](evidence/live-os/autonomy/dev3-draft/avd.json)对照 11 个状态、8 次界面采证和 4 次应用进程重启。外部清空、替换、旧修订拒绝和受保护写入都符合预期。这里使用了独立分支配套的 Assistant 和 Broker，后续组合版本的 Agent APK 与它逐字节一致。跨页面并发、真实发送保留的竞态仅在主机模拟了时序。超限稿件由内存与热切保护保留，未写入持久存储前仍不抗断电。

### 4. 冻结后的两道独立开发诊断

[候选冻结](evidence/live-os/autonomy/dev3/integrated/freeze.json)早于[独立出题清单](evidence/live-os/autonomy/dev3/integrated/protocol/manifest.json)。两道题在不同的空白 AVD 上运行相同的四包，实际运行身份与预检见[第一台](evidence/live-os/autonomy/dev3/integrated/preflight.json)和[第二台](evidence/live-os/autonomy/dev3/integrated/preflight-second.json)。两台均未达到完整系统盲测放行条件。每题的追问在首问回合之后才提供给设备。以下只报告已经操作的部分。

- [加号改写](evidence/live-os/autonomy/dev3/integrated/q1.json)。手机生成并提交了改动。点按空白输入框旁的加号，待办标记出现，但直接输入未能继续。草稿 AB 中间点按并键入 x 后得到 `AB[ x] AB`。选区替换也失败。[追问](evidence/live-os/autonomy/dev3/integrated/q1-followup.json)后，选中 tea 点按会重复整句。模型访问了不存在的属性。已[撤销两个修订](evidence/live-os/autonomy/dev3/integrated/q1-undo.json)，保留当时的非空草稿。判失败。
- [金额合计](evidence/live-os/autonomy/dev3/integrated/q2.json)。模型生成并提交新模块，未接入现有入口。输入 `$2` 后未观察到应有的合计。[退款追问](evidence/live-os/autonomy/dev3/integrated/q2-followup.json)未交付，已[撤销第一次修改](evidence/live-os/autonomy/dev3/integrated/q2-undo.json)。判失败。此项撤销时草稿为空。

[交互记录与截图摘要](evidence/live-os/autonomy/dev3/integrated/interactions.json)列出已测和未测范围。其余步骤未验证。独立题已公开，后续都是已知回归。两项都不能算作正式轮次。

### 5. 修复必须经得起反例

外部 TypeScript 6.0.3 审计在内存中按原始文件与差异重建源码，校验两端摘要后发现[首版](evidence/live-os/autonomy/dev3/integrated/q1-types.json)和[追问版](evidence/live-os/autonomy/dev3/integrated/q1-followup-types.json)都有 TS2339。随后[在 Android 上独立复验](evidence/live-os/autonomy/dev3/integrated/post-run-typecheck.json)，基线不报错，两份生成版本都命中同一属性。这一步是回放，不能充当模型自行发现问题。

后续使用固定 SHA 的 ARM64 检查器与内存文件系统。原始源码取自生成预演摘要时的同一快照。只比较新出现的 TS2304、TS2339 和 TS2551。已存在错误、跨文件类型、any 和抑制指令仍可能影响判断。另用编译后的真实依赖图检查新模块是否接入已有入口。静态可达不能保证画面或业务结果正确。

一次[中断样本](evidence/live-os/autonomy/dev3/typed/interrupted.json)只记录到第七步。停止另一台测试模拟器时，共享的虚拟网络服务终止，两个模拟器意外退出。重启后旧任务终止，代码仍为基线。保留中断样本，不计作拦截。最后一次[开发包](evidence/live-os/autonomy/dev3/release/artifacts.sha256)重新运行两个已知反例。

- [第一题复测](evidence/live-os/autonomy/dev3/release/known-one.json)生成与原失败版本同摘要的修改。这次在发布前，Android 单文件检查用时约 177 毫秒，发现第 1299 行的问题。第二份修复稿也因类型错误被拒。回合终止，原版仍运行。[真实失败提示](evidence/live-os/autonomy/dev3/release/visible-error.json)同时出现在顶部和任务卡片。
- [第二题复测](evidence/live-os/autonomy/dev3/release/known-two.json)在第 14 步返回 `LIVE_AUTHOR_UNREFERENCED_MODULE`，未接入的新增模块没有发布。模型仍未在预算内完成交互。

两项复测证明可拒绝这些错误，未实现对应功能。下一轮重点是将类型和可用回调提早提供给模型，令设备自己执行输入、选区、显示与副作用的验证。正式性能仍需同一真实设备、同效果、相同起点和终点的提交、目标像素及可交互证据。旧 Pixel 9 记录只见[N7 组件基准](docs/live-os/status/next-integration.md#pixel-9-无声测量)。

## 2026-12-13 · Dev4 类型提示实验

Dev3 已发布到本地归档的检查器可以拦下未知属性。后续增量让 TypeScript 检查器在同一文件中解析接收者类型，最多给第一次新增错误返回 12 个可访问的属性名，供当前私有修复提示使用。对照原始文件和候选摘要，[主机回放](evidence/live-os/autonomy/dev4/type-hints.json)仍在第 1299 行报告 TS2339，并给出 12 个候选，排除了被拒的成员。8 组检查器测试、Java 反馈过滤测试和 Android 构建通过。两次 Android 检查器构建逐字节一致。未验证新提示能否在设备内修复交互，不计为盲测或 Dev3 的设备结果。Dev3 归档保持原摘要，两个版本的 Broker 与检查器不可混用。

<a id="dev4-hints"></a>
### Dev4 · 可用成员提示的设备对照

在新建的无账号、无声、断网 AOSP 模拟器 `LiveOS_Hints` 中重放已公开的加号交互题。这是开发回归。两次均从工厂版本开始，分别使用空白会话，复用同一 TakuAgent、量化模型和执行程序。只对本次隔离环境的 Assistant、Broker 和检查器进行更新，没有安装到 Pixel 9。

[首次设备运行](evidence/live-os/autonomy/dev4/first-list.json)显示，按声明顺序截取的 12 个成员全部为状态，代码中实际使用的更新回调未进入名单。改为核对同一个接收者的符号绑定，在邻近范围的真实引用、可用方法和其他状态之间轮流取样。局部同名变量不能充当当前对象的证据。Java 在 280 字符预算内只拼接完整名字。二次修复已插入的独立节点时也要传入类型错误，不能重复只给出原始插入指令。

[第二次设备运行](evidence/live-os/autonomy/dev4/ranked-list.json)与第一次的首稿、修复稿完整 SHA-256 分别一致。两次都先在第 1299 行、再在第 1297 行报 TS2339，未发布，工厂版本继续运行，检查时没有残留草稿或待发送请求。两次回合分别为 168.7 秒与 162.4 秒，不能以两次失败推导提速。

[Android 检查器的单独回放](evidence/live-os/autonomy/dev4/android-worker-replay.json)证明排序后能将原来遗漏的真实回调提供给修复路径。另一个反例是在 32 个方法后声明状态字段，修正候选分组溢出后该字段仍能入选。最后一版的检查器已在同一模拟器单独验证，并在主机运行 10 组测试。完整主机测试使用上一个排序版本，9,320 项 LiveUI 检查通过，最新分组修正之后仅重建了配套 Android 程序，没有把完整回合复测算在最后一个构建上。需要继续验证实际状态的读写方式、作用域内的局部变量与回调签名能否帮助模型正确处理交互。

<a id="dev5-callback"></a>
## Dev5 · 用调用现场修复错误回调

对照 [Dev4 的两次失败](#dev4-hints)，属性名称能说明哪些字段存在，却没有说明周围组件如何组合状态读取、写入和焦点恢复。继续加长名称表会挤占实际代码的上下文。扩大整文件替换范围又可能损伤已有的行为。这里选择由设备上的 TypeScript 编译器找出相同符号的既有用法，用于小范围修复。

1. 检查器在首个新增属性错误处查找同一接收者上的真实方法调用、被局部变量遮蔽的外部声明和已有读取。只返回候选文件中的行号。优先给出旧的同块调用链，排除不同绑定、修改区和其他事件处理器的参数。Broker 只会选用与预演前一致的整行，限制行数与字符预算。示例是只读信息。
2. 如果编译器能够确定含错的箭头函数体，而且修改前后保留了同一段外层源码，修复就限定在这个函数体。两侧源码、回调签名、其他控件和文件不接受来自该指令的写入。新稿必须重新解析并由检查器证明替换区域与一个完整的回调块逐字对应。模型声明成功或只看首尾大括号都不能替代这项确认。
3. 主机重放还发现模型会把外部对象绑定到一个同名新变量，在初始化时读取自己。新增 TS2448 和 TS7022 诊断。后续修复即使换了错误类型也须维持原回调边界。检查器按单文件作业，对于导入类型、任意类型和运行时行为仍有盲区。静态通过无法判定业务行为。
4. [首次设备对照](evidence/live-os/autonomy/dev5/usage-repair.json)使用原来的中文请求。首稿摘要和 Dev4 一样，设备在发布前捕获 TS2339。新修复稿通过了私有编译和回调边界核验，但模型在最终复核阶段选择停止。原版继续运行，交互不能算通过。随后补入修改前的原始回调行为，供修复及确认两步对照。

### 独立验证

- [当时的检查器回放](evidence/live-os/autonomy/dev5/checked/worker.json)在无账号、禁网的 ARM64 AOSP 模拟器内进行，复用原始题目生成的错误源码。检查器找到了 9 个已有使用点，另以含非 BMP 字符的合成源码核对 UTF-16 坐标，正常回调块通过，夹带另一个事件处理器的替换被拒绝。检查器不执行输入代码。
- 新构建的 17 组 Go 检查器回归和 9,329 项 LiveUI 主机检查通过。其中覆盖同名绑定、连续调用、CRLF、非法坐标、额外属性、错误类型切换、原函数体保留和实际编译器调用。热槽主机测试 853 项、接口族测试 772 项通过。测试只证明其实际覆盖范围。
- 沿用 [本地构建和运行文档](docs/live-os/local-author.md)，使用当前 Broker 和检查器的配套摘要。仅使用专用 AVD，没有修改 Pixel 9、常规运行模式或生产系统。没有新增业务按钮、规则配置页或特定需求的宿主实现。这是已知题回归，正式盲测仍须重新冻结出题。

### 首帧提交后的失败

[第二次设备对照](evidence/live-os/autonomy/dev5/checked/turn.json)中，模型同意发布。加号的新回调在点击时才执行 `useRef`，还引用了作用域外的 `text`。[项目类型检查](evidence/live-os/autonomy/dev5/checked/project-types.json)事后报告 4 处 TS2552。当时的单文件检查器遗漏了这种带建议名称的诊断。项目类型检查也没有识别违反 Hook 调用规则的行为。

在空白测试会话点按原加号，应用因 `Invalid hook call` 崩溃。[设备日志和恢复证据](evidence/live-os/autonomy/dev5/checked/rollback.json)显示同一进程于 11:29:27.601 提交首帧，于 11:29:59.336 崩溃。间隔 31.735 秒，不能当作点击耗时。重新启动仍加载原错误版本。受信 QA 调用一次 `liveui/undo` 后确认已回到 `factory`，空草稿版本一致，无待处理提交。此次没有观察到自动回滚。[热槽代码](system/agent-app/modules/taku-agent/android/src/main/java/org/agentos/agent/bridge/hotbundle/HotBundleSlotManager.kt)按启动后 30 秒内和连续两次早退处理已提交版本。本次仅一次且已过窗口，不能据此断定早退保护失效，也不能把延迟崩溃算成已保护。未扩大自动回滚条件。

### 用原事故代码验证新检查器

检查器现在同时识别 TS2552 与内部诊断 90001。后者解析导入绑定，优先报告 JSX 事件处理器中直接调用 React Hook 的位置。覆盖命名导入、别名、命名空间、类型断言、局部处理函数及 React `useCallback` 的内联函数。独立复核发现普通渲染属性会误报、类型断言可能漏报，以及首次 TS2552 未提供函数体范围，已修复并加入回归。当前限定 `on[A-Z]` 事件名，不能覆盖任意间接调用、跨模块封装和自定义 Hook。

[同一份输入的新旧版对照](evidence/live-os/autonomy/dev5/guard/standalone.json)使用两份文件的 SHA-256 验证恢复结果。旧 Android 检查器返回空列表，新版在相同输入检出 1 处 90001 和 4 处 TS2552，行列与主机回放完全相同。新版从离线归档构建的 Android 二进制与独立构建逐字节相同。21 组检查器测试、9,333 项 LiveUI、853 项热槽、772 项接口族主机检查通过。Android 接口检查缺失 0 项。

在仓库根目录用新构建的主机检查器复验。`HAIPRO_TYPECHECK_WORKER` 取[构建说明](flavors/haipro/liveos/typecheck/README.md)中的主机可执行文件。命令只向检查器传输字符串，不执行事故代码。

```bash
node <<'JS'
const fs = require('node:fs')
const assert = require('node:assert/strict')
const { execFileSync } = require('node:child_process')
const { restore } = require('./flavors/haipro/liveos/acceptance/check-candidate-types.cjs')
const dir = './evidence/live-os/autonomy/dev5'
const [row] = require(dir + '/checked/turn.json').files
assert.equal(row.path, 'src/components/AgentChatScreen.tsx')
const before = fs.readFileSync('system/agent-app/' + row.path, 'utf8')
const input = JSON.stringify({ path: row.path, before, after: restore(before, row) })
const actual = JSON.parse(execFileSync(process.env.HAIPRO_TYPECHECK_WORKER, [], {input}))
assert.deepEqual(actual, require(dir + '/guard/standalone.json').after.reply)
JS
```

### 在主聊天重跑同一请求

[最终版本预检](evidence/live-os/autonomy/dev5/guard/preflight.json)核对了隔离环境、Broker 和配套文件。预检不能证明交互完成，也不具备正式盲测资格。

[真实离线回合](evidence/live-os/autonomy/dev5/guard/turn.json)先出现 TS2339，随后手机重新生成的修改稿与此前引发崩溃的文件具有相同的完整 SHA-256，发布前被 90001 拒绝。模型再次尝试时发生语法错误，任务以 `LIVE_AUTHOR_INVALID_REPAIR` 结束。[设备状态](evidence/live-os/autonomy/dev5/guard/state.json)仍是同一次启动的 `hp-3-base`，未发布错误版本，无待处理构建或回执。只验证了空白合成会话。需求本身仍未通过。

设备记录的本次回合为 119.006 秒，模型推理合计 113.294 秒，两次类型检查合计约 348 毫秒。只代表这一轮失败回合的时间分布，未测到成功呈现或交互可用时间，不能推导加速比。下一步先验证手机能否在隔离副本中执行修改后的事件，并依据实际状态差异定位错误。避免把真实用户会话作为首次触发的测试环境。

<a id="dev6-isolation"></a>
## Dev6 · 在手机的独立进程里试运行新回调

### 为什么要在发布前执行代码

Dev5 的 [崩溃记录](evidence/live-os/autonomy/dev5/checked/rollback.json)说明，提交首帧时有些代码一次都没运行。单文件静态检查能排除确定的错误，不能覆盖运行时异常。复用已登录的界面直接触发会产生真实副作用，在有系统权限的 Broker 里运行任意代码也不合适。采用了设备端一次性 Android 隔离服务，载入从宿主 APK 核对过摘要的 Hermes 及 JSI 库。无需建立第二个 ReactHost，不进入现有加载路径，不操作真实草稿、进程或账号。

- [构建及复验](flavors/haipro/liveos/probe/README.md)只面向离线 ARM64 AOSP 开发模拟器。模型生成测试输入与断言，不能在测试命令里提交替代实现。Broker 按编译器已核实的 UTF-16 范围截取候选函数体，以标准输入投递。回执核对探针 APK、输入摘要、隔离 UID 和进程号。私有任务记录还关联函数体摘要与预演计划摘要。
- 同步函数体调用前后，断言必须依次为假、真。另建全新运行时，用同一输入和断言测试空函数，前后都应为假。这个对照可以排除一部分由断言自身修改状态造成的假阳性。它不能保证断言的完整性或验证真实闭包。测试通过仍需模型确认发布，执行前继续核对原计划。
- 当前只覆盖已由编译器限缩到同步、无参箭头函数体的修复。异步、事件参数、依赖调用者状态等情况拒绝认证。直接通过的首稿和其他修改没有这层检查。真实挂载、布局、焦点、系统副作用和进程恢复仍须另证。

### 反例和验证

1. 最初的隔离 APK 只带原生库，缺少 FBJNI 工作线程的 Java 初始化。最简单的算术就会导致隔离服务无法执行或崩溃。补齐对应版本的线程初始化、固定库及头文件摘要后，重新验证。另一次在 Broker 传输测试中发现 Android 安装目录含包名中的点，原路径校验误拒绝。改成精确限定包名及安装后缀，再对真实 APK 取摘要。
2. [隔离服务的 18 项实测](evidence/live-os/autonomy/dev6/probe.json)覆盖真假值、编码、全局隔离、原生桥缺失、空函数对照、抛错、死循环及下一次恢复。已核对已读回执不能再取。[修正安装路径后的传输实测](evidence/live-os/autonomy/dev6/next/transport.json)通过同一设备的实际 `LiveAuthorProbe.run` 得到成功、失败和异常三个结果。使用辅助测试 DEX，输入为合成数据，未向运行中的用户进程加载测试类。
3. 独立复核发现旧提示允许另一回调的局部变量及初始化代码进入示例，还发现模型自写断言可能有副作用、缺少类型检查时可能绕过测试、异步和带参数的回调无法按无参方式验证。已修正诊断示例的绑定范围、加入空函数对照、配套配置检查和编译器参数检查。仅在原文件、同一位置、两侧源码完全一致时，跨诊断保留之前核验的只读示例。解析失败可在同一个函数体内继续修复，不能扩大修改范围。
4. 最终构建的主机检查通过 25 组检查器测试、9,602 项 LiveUI、853 项热槽、772 项接口族和 17 项时钟检查。Android API 缺失 0 项。独立评审发现的问题均按其范围保留在此处。没有正式 PR 评审结论。

### 已知题回归和历史对照

- [第一次主聊天请求](evidence/live-os/autonomy/dev6/first/turn.json)共 162.47 秒。首稿和三份修复稿均出现未知属性，任务因再次给出相同修复而结束。设备保持工厂版本。修正上下文后，[第二次回合](evidence/live-os/autonomy/dev6/next/turn.json)共 150.29 秒。首稿仍有属性错误，接着三次修复都在第 1298 行遇到语法错误，最终也未发布。这两次都没有进入测试步骤，无法用它们证明完整链路或加速比。
- 为了验证模型会不会自己发现一个真实缺陷，复用 Dev3 已公开的[有缺陷回调](evidence/live-os/autonomy/dev3/checked/source.json)和[修复回调](evidence/live-os/autonomy/dev3/focus/source.json)。两者都由手机生成。用 TypeScript 语法树只提取两个按钮的函数体，测试生成时只给模型看原请求、追问和修复后的函数体。较早的错误实现只在执行相同断言时出现。电脑没有编写断言或替模型给出预期结果。
- [首轮对照](evidence/live-os/autonomy/dev6/next/paired.json)中模型放弃。可能是因为请求还包含可见性和样式，单个函数体无法验证这些内容。随后明确区分函数的直接状态变化与需单独验证的界面要求，保留放弃路径。用辅助测试 DEX 暂时替换提示构建类，[同一输入的重放](evidence/live-os/autonomy/dev6/next/narrowed-test.json)中，手机生成的一份测试让修复稿通过、缺陷稿失败。这个对照只说明测试区分了这两份代码。
- 随后用[最终构建](evidence/live-os/autonomy/dev6/verified/artifacts.sha256)复验。辅助 DEX 只含 `ProbeReplayTest`，没有替换模型或协议类。[最终回放](evidence/live-os/autonomy/dev6/verified/paired.json)与上轮输入、测试文本及两份送测数据的 SHA-256 一致，仍然区分了错误和修复版本。测试生成耗时分别为 6.886 秒和 7.193 秒，不能当作用户等待时间。归档只保留测试文本的摘要，没有保存完整模型输出。两个运行实例的 PID 与隔离 UID 都不同。另以[传输测试](evidence/live-os/autonomy/dev6/verified/transport.json)验证最终 Broker 的三个回执。没有在最终包上重新运行完整自然语言编辑回合。
- 重装开发助手后，宿主尚未启动时[预检未通过](evidence/live-os/autonomy/dev6/verified/before-bootstrap.json)。在原隔离会话启动聊天宿主并执行 `liveui/bootstrap`，返回 `existing`，[复检](evidence/live-os/autonomy/dev6/verified/preflight.json)确认配置匹配，[工作区](evidence/live-os/autonomy/dev6/verified/state.json)处于工厂版本。辅助测试进程运行过模型，不表示新启动的常驻 Broker 已执行推理。最终预检的 `runtimeReportedVerified` 仍为假。未操作 Pixel 9，未进行正式盲测。

<a id="dev7-bodies"></a>
## Dev7 · 让手机从错误中恢复

### 对照与选择

Dev6 的两轮回合都卡在生成阶段。用已归档的首稿、实际组件和相同本地量化模型做主机诊断。第一种方式继续给出完整的错误函数体，模型重用了不存在的属性。第二种方式要求只输出 JavaScript 函数体，仍有猜测外层字段的现象。第三种方式额外展示同一作用域的读取、实际访问过的字段，以及另一条调用链消费计算结果的位置。部分主机候选已能区分空值与选区。不同生成结果仍存在漏处理选区、焦点和偏移的反例。主机结果只用于开发选择，没有交付给手机。

- [在模拟器回放原首稿](evidence/live-os/autonomy/dev7/worker.json)。输入为 Dev6 首次编译失败的文件，按完整摘要核对。新版检查器从其他处理器的局部声明中，追踪同一符号随后真实读取的成员名。当前反例中 `range` 的字段为 `start` 和 `end`。名称来自语法树，不在运行时代码或提示中预写。检查器和 Broker 只给出只读参考，所有业务实现仍由模型生成。
- 只有已确定的回调修复允许返回原始源码块或 `SKIP`。这个改动去掉一层 JSON 字符转义和重复撰写测试说明的开销。普通编辑与发布仍使用原命令协议。诊断只记录分类、位置、行数、字节数和摘要。两份草稿在同一行报错不足以证明失败原因相同。
- 上一轮有重复稿在记录步骤之前被拒绝。[重算推理时间](evidence/live-os/autonomy/dev7/dev6-timing.json)按 `timings.calls[].runner.elapsed_ms` 汇总。首次回合为 155.431 秒，第二次为 144.375 秒，分别比原步骤汇总多 11.813 秒和 13.719 秒。两个回合的整体计时未改变。不把失败尝试作为成功修改的速度依据。

### 主聊天首次走进测试阶段

[Dev7 首轮](evidence/live-os/autonomy/dev7/turn.json)与 Dev6 同一条中文请求、同一份首次失败的文件。第一次修复后，模型生成的 15 行函数体通过编译及 AST 边界核对，进入真实隔离测试。测试异常后，模型又给出相同函数体，被拒绝发布。总计 130.397 秒，其中模型推理 120.480 秒。首轮改进只到隔离测试。

使用原首稿的诊断和同一端内模型连续重放修复与测试生成。单独重放后一个请求时输出不同，只有连续重放的函数体、测试输入和整体执行请求三个摘要都匹配。[复现记录](evidence/live-os/autonomy/dev7/reproduced.json)保留这次公开开发回归的合成输入。相同执行请求再次抛错。分开检查发现，准备代码把函数挂在全局对象，候选需要对象属性上的函数。两个字符的样本还使用了起止为 5 和 7 的选区。初始断言为假仍不能保证输入有效。候选本身也有问题，例如把选中内容替换后的光标位置按原光标加长度计算。

[新版检查器重放同一候选](evidence/live-os/autonomy/dev7/observed/bindings.json)识别了两个外部调用路径。现在测试环境直接在这些路径上记录实参。运行候选前在独立进程核对准备代码与初始断言。失败即停止。通过后若候选需要纠错，模型只能改同一函数体一次。重新检查语法树、来源和预演计划，用相同测试和记录器重放。原判据不能在第二次执行前被替换。

### 第二次请求与验证边界

[更新观察器后的主聊天回合](evidence/live-os/autonomy/dev7/observed/turn.json)用时 128.417 秒，其中推理 118.357 秒。与前一回合的首稿、修复稿文件摘要分别一致。设备确认了两个接收路径，准备代码与初始断言通过。执行后断言为假。再次生成得到相同代码，按原规则拒绝发布。没有执行第二份候选。固定测试的成功重放和失败终止均有主机协议回归，尚未在自然语言设备回合中观察到重试后成功发布。

[独立复查](evidence/live-os/autonomy/dev7/observed/isolated.json)用匹配的函数体、测试和完整执行请求再次验证了原断言失败。合成文本为 `Hello world`，选区取左闭右开的 [3,7)，因此替换后应为 `Hel[ ] orld`，光标位置为 7。实际文字正确，光标为 10。模型把预期文字写成在原文开头加前缀。合成输入中的光标 6 和选区终点 7 也不一致。仅通过独立测试对比，不修改原断言，不让这些结果授权发布。实际焦点和系统输入事件未验收。

独立复核还发现读取示例可能携带赋值、自增或删除操作，原观察器对象也可被源码直接覆盖。新版排除明显写操作和包装后的方法调用，省略不消费计算结果的后续调用，保留可选引用方法名。拒绝观察器路径前缀冲突，实际列表保存在隔离进程的闭包内，对外只读并冻结参数数组。[最终包的 7 项设备回归](evidence/live-os/autonomy/dev7/verified/observer.json)确认直接覆盖全局、方法槽或数组下标会失败，后续正常请求仍可执行。该机制仅记录每个目标最后一次的实参，嵌套对象仍为引用，不能判定重复调用或证明没有其他副作用。

[最终预检](evidence/live-os/autonomy/dev7/verified/preflight.json)和[工作区状态](evidence/live-os/autonomy/dev7/verified/state.json)为配置证据。最终只读保护更新后没有再运行完整主聊天需求。检查器 36 组、LiveUI 11,135 项、热槽 853 项、接口族 772 项、时钟 17 项主机检查通过，Android API 缺失 0 项。没有操作 Pixel 9、正式盲测或同效果的性能比较。

<a id="dev8-agent"></a>
## Dev8 · 让日常手机 Agent 私下预演改动

### 路径选择

Dev7 把修改推进到了隔离测试，但本地生成器受专用模拟器和离线权重约束。日常手机使用的工具通道已有回合绑定、权限、取消和重启处理。[本轮实现](docs/live-os/phone-proposals.md)复用这些能力，把模型选择与源码预演分开。现有受信 shell 命令和用户界面不变，没有新增面板。手机工具只接受已授权活动回合，重用整文件摘要、已有字面替换校验、私有预演和带非空计划摘要的发布路径。

- [离线推理对照](evidence/live-os/autonomy/dev8/model/README.md)为两个模型分别提供同一历史请求和独立合成题。主机上 Qwen3.5-4B 在第一题有三处完整工程类型错误，旧模型则有逻辑问题。第二题两者都没有给出可接受的代码。另以固定输出作[缓存实验](evidence/live-os/autonomy/dev8/model/cache.json)，新模型追加可复用 214 个 token，重复和分叉均为 0。样本小且是主机侧，保留现有模型。没有向外部推理服务提交任务、凭据或用户代码。
- 取消测试最初只改变授权标志，独立审查增加线程中断，复现恢复失败。中断会关闭原线程的文件通道。现在手机工具通过撤销标记合作取消，交接前写入失败由独立线程在调用者持有原工作区锁时恢复文件，保留中断状态。交接后不再把取消当作未发布。独立复查重跑原反例，工厂工作区逐文件一致。故障断电与进程强杀仍需分开验证。
- 设备首次运行检查包路径失败。SELinux 拒绝系统包管理服务向根用户专用模型目录写临时输出。把命令元数据移至运行目录后，在 Enforcing 下复测通过，未放宽权限。
- [第一轮设备预演](evidence/live-os/autonomy/dev8/android-proposal.json)发现，原断言失败后，若改为只检查文字，已知光标错误仍在却能得到一份可发布的预演。测试驱动丢弃该提案。最终版绑定同一回合、文件路径和基线下的失败测试，保留替换锚点、准备代码、断言和实际记录器摘要。预演凭据过期不抹去失败记录。未运行候选的准备错误允许修正。回合结束、权限撤销或 Broker 重启时清理。

### 验收范围

[最终开发包](evidence/live-os/autonomy/dev8/pinned/artifacts.sha256)在独立 ARM64 AOSP 模拟器启动，关闭开发用本地聊天模型。使用单独测试 DEX 读取[已注册工具](evidence/live-os/autonomy/dev8/pinned/schema.json)，确认只有一个 `live_ui`，且拒绝无活动回合的直接执行。[设备事务测试](evidence/live-os/autonomy/dev8/pinned/android-proposal.json)直接调用同一个生产提案实现，得到 TS2304、原断言不通过、同回合删减或替换测试被拒绝的结果。独立的文本检查在另一条合成回合单独预演并丢弃，跨回合丢弃也被拒绝。所有测试均未发布。[结束状态](evidence/live-os/autonomy/dev8/pinned/android-state.json)确认有效版本和工作区仍为工厂基线，草稿为空，没有待处理回执。

主机采用真实 esbuild 和测试宿主。11,211 项 LiveUI 检查含并发发布一次、消费凭据、撤销、草稿保护、跨回合拒绝及中断恢复。热槽 853 项、接口族 772 项、时钟 17 项通过。原生路由及视图路由套件通过，其中 Agy 手机入口 60 项基于测试替身，覆盖只读与询问模式、跨回合身份、授权失效等。Android API 缺失 0 项。

本轮没有验证真实 Agy 模型选择工具或端到端发布。旧的 shell 提交路径仍独立可用。一般构建仅编译，扩展类型检查和回调 VM 受开发环境限制。专用 Pixel 9 已知无线连接返回 `device offline`，重连原地址得到 `Host is down`，未操作其他手机。无新的正式盲测、真机性能或毒包结论。

<a id="dev9-visible"></a>
## Dev9 · 从正在使用的控件定位实现

Dev8 已能在 Android 预演模型交来的候选，尚未由真实主聊天调用。Dev7 的模型为找到目标往往多次搜索、读取重叠窗口。这里比较直接重写整页、只按屏幕名称猜源码、按真实界面和语法树共同定位三条路径。前两者容易扩大编辑范围或把同名控件混在一起。第三种保留通用搜索与放弃选项，只在证据足够时提供快捷入口。

- 当前界面只采集有交互能力的静态标识。工作区未发布、有冲突或未确认当前版本时，不向模型提供候选函数体。签发前再次比对原始快照、当前文件哈希、原始正文、替换范围、测试输入与候选计划。
- 模型选择现有事件后，设备将未加工的测试输入和断言交给 `NativeBridge.phoneCall` 的 `taku_phone.live_ui`。授权来自真实主聊天回合，取消令牌跟随该回合，等待方不持工作区锁。只有同一回合、原始快照、完整候选和预演摘要都匹配时才接受确认。未通过或无法判定时不能自动换用其他工具投递。
- 独立审查指出，读取前检查工作区不够，必须在同一锁内取出已确认的文件。另一个反例是隐藏的静态按钮和另一个引用相同字符串常量的动态按钮。新增锁内快照、重复可见标识剔除、冲突字面量过滤。运行期任意拼接产生的重名仍可能静态不可见，所有定位只作提示。

### 冻结后的开发诊断

[冻结的开发包](evidence/live-os/autonomy/dev9/freeze.json)及[预检](evidence/live-os/autonomy/dev9/preflight.json)先于出题。独立 QA 只拿到英文聊天界面和现有附件入口描述，未读项目代码。限于离线、无账号、静音模拟器里的现有控件行为，不能作为正式盲测。
