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
