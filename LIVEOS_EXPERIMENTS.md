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

在仓库根目录、已启动的无个人数据专用 AVD 中运行。`autonomy.py` 只读，要求指定主用户、模拟器、暂存 Broker 路径与文件摘要。下面对应 Dev0，使用其他构建需要重新冻结。退出码 2 表示配置检查未通过，0 也仅表示所列配置条件满足，不能作为盲测放行。脚本不会证明正在运行的进程就是所列 JAR，也不会证明工具包与活动层内容都已冻结。没有这些独立证明不得签收。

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
