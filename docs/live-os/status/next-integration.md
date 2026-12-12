# 下一代 LiveOS 开发验收记录

2026-12-13 · 基线 [#196](https://github.com/programmerguys/haipro-os/pull/196) · `b61e3f26` → `integration/live-next`。应用与 Broker 源码停在 `ccdda45c`，后续提交仅整理说明和证据。本轮产物供开发验证，尚未提交 GitHub、合入主线或通过发布门禁。

## 已打通的路径

进入全部任务的「修改这里」，选择任务详情中的进度，预览并保留。Agent 可以回读同一项修改，也可以只撤销这一项。任务详情将受支持的展示变化交给局部 GenUI 视图。原任务的执行与提示仍由原来的系统负责。对其他应用、原生系统组件和未注册动作的改写范围没有扩张。

| 本地评审分支后缀 | 主要变化 | 还需验证 |
|---|---|---|
| [01](N1.md) | 统一有效版本与请求回执，场景两条数据一次写入 | 真实热槽迟到回滚、系统壳 |
| [02](N2.md) | 任务身份、计划预览、版本条件写、同键去重 | 真机切用户及撤权 |
| [03](N3.md) | 原生局部区域、绑定代次、绘制及动作证据 | 同一目标的像素和交互 |
| [04](N4.md) | 在任务详情挂载区域，保留草稿和滚动锚点，保护进行中的输入 | 真实输入法、连续手势和音频 |
| [05](N5.md) | 策略表命中与无副作用回放，按准确回合分派提醒 | 真实 Home、锁屏和通知预算 |
| [07](N7.md) | 按项历史、回退、救援和持久化优化 | 整机断电、真机加载故障 |
| [06](N6.md) | 修改这里、预览、保存、停用、撤销、组合详情 | 正在运行的真实任务和完整无障碍验收 |
| [08](N8.md) | 两回合组合、原文核验及 Notebook 链接草稿 | 两个独立的真实结果与有来源截图 |

评审栈按上表排列。每个 `review/live-next-NN` 都以前一行作为差异基准，01 从 `b61e3f26` 起。07 在 06 前提供撤销。组合控件随 06 提供，组合执行和截图对象需要 08。集成分支保留实际开发顺序，08 与集成分支的完整文件树相同。正式 PR 仍按[原设计](../next-generation.md)与[工程契约](../../HOT_RELOAD_EXECUTION_CONTRACT.md)从已具备依赖的主线提交，逐项独立评审。

## 复验结果

- App 类型检查、ESLint 通过。重新构建生产拆包，1,590 个 vendor 模块和 352 个应用模块，链接冲突为零。以该产物运行 Node 套件，1,337 项通过，零跳过。最后一次编辑器修复从上一版拆包生成真实增量，2 个模块、38,574 字节 Hermes 补丁，模块 ID、依赖和定义逐字节回链通过。没有在手机上激活该补丁。
- Android 单元测试通过 1,243 项，Home 699 项、Agent Bridge 544 项。开发签名的三个 APK 通过 apksigner 检查。模拟器安装文件与本地四份文件的 SHA-256 一致。
- `test-livecap-host.sh` 通过六组。任务组合测试先复现替换原文后仍显示旧结论，修复后列表、详情和新生成的 Fusion 投影一致。历史和恢复测试先复现清理后 diff 冲突、救援中断后无法重试，修复后回归通过。主机夹具不计入设备验收。
- 隔离 AOSP API 37、ARM64、host GPU、关闭音频。真实安装应用，手动启动 Broker。能力生命周期 17 → 21，重复提交未重复执行，撤销后所有原有活动项一致。Live Lab 启用截图引用后 Agent 读回 22，Agent 撤销后 UI 自动更新到 23，选择器和诊断面板一致。未发送截图。最后的任务编辑器修复在同一 AVD 验证进度 → 紧凑 → 进度，序号 25 → 27。预览没有写入，撤销后按钮和读回状态自动一致。
- 初次在空数据总线写入 63 个主题后，再提交需要两项的场景，失败前后序号均为 63。释放一项后两项同时发布，最终 64 个主题，清理后为 0。最终构建复跑拒绝前后序号均为 191，成功代次 193。序号包含历史清理操作。
- 空白 AVD 未登录模型，预检找到 0 个组合、0 个有来源的截图。没有创建虚构输入。完整 Taku SystemUI 和系统运行服务未随 AOSP 提供。灵动岛、提醒次数和真实任务数据均未在这个环境签收。

## Pixel 9 无声测量

独立目录中的 ART 进程只操作测试声明，设备处于休眠状态。未覆盖安装 APK，未切换热槽，未更改声音设置。原应用进程和槽状态在测试前后相同。未触发音频和振动测试。基线和优化版各 90 次，保留离群值。[原始数据和构建摘要](../../../evidence/live-os/N7/pixel9-art.json) · [测试方法](N7.md)。

| 操作 | 原版 p50 / p95 | 优化后 p50 / p95 |
|---|---:|---:|
| 创建本机计划 | 3.17 / 4.95 ms | 1.90 / 2.36 ms |
| 本地提交并持久化 | 50.99 / 73.50 ms | 30.57 / 47.15 ms |
| 策略决策微测 | 0.81 / 2.08 µs | 1.26 / 3.54 µs |

本地提交 p50 下降 40.1%，p95 下降 35.9%。优化后的最慢提交仍有 276.8 ms，策略微测这轮变慢。数据采自存储优化版本，早于最终救援修复。没有包含从操作到目标上屏、动作可用的完整过程，不能与 #185 单次源码热更新相除。100 倍目标尚未验证。

## 如何复验

在仓库根目录运行下列命令。应用脚本需要工程的 Node 依赖、JDK 17、Android SDK 及已生成的 Android 工程。

```sh
bash system/assistant/test-livecap-host.sh
bash system/assistant/test-liveos-families-host.sh
bash system/assistant/test-agent-gateway-host.sh
bash system/assistant/test-system-ai-host.sh
bash system/assistant/test-fusion-tasks-host.sh
bash system/live-kernel/test.sh
(
  cd system/agent-app
  npm run typecheck && npm run lint
  node scripts/build-split-hbc.cjs --out "$PWD/out/next-split"
  HAIPRO_REAL_BASE="$PWD/out/next-split" npm test
  cd android
  ./gradlew :taku-agent-bridge:testDebugUnitTest :taku-home:testDebugUnitTest
)
```

以下仅适用于已装匹配的 Assistant、Agent、Notebook、运行对应 Broker、无个人内容的隔离测试 AVD。编辑器测试要求无任务的测试账号和 Android 36 SDK，编译并临时安装自测组件，结束后移除该组件。场景测试要求空总线，截图开关测试要求空 Notebook。验证真实来源时改用有合格测试数据的 AVD，按 [N8](N8.md) 的参数指定目标。

```sh
D=flavors/haipro/liveos/acceptance
python3 -B "$D/capabilities.py" --serial emulator-5662 --avd LiveNext_N1
python3 -B "$D/edit-here.py" --serial emulator-5662 --avd LiveNext_N1 --out out/editor-proof
python3 -B "$D/owner-parity.py" --serial emulator-5662 --avd LiveNext_N1 --out out/next-proof
python3 -B "$D/scene-transaction.py" --serial emulator-5662 --avd LiveNext_N1
python3 -B "$D/source-evidence.py" --serial emulator-5662 --avd LiveNext_N1
```

[当前可用接口](../../../system/assistant/assets/skills/haipro-live-os/references/livecap.md)共 24 个操作。脚本依次检查 Provider 和 Broker 的结果。只读预检不验证真实来源。原生 draw 及首帧回调也无法独立证明用户看到目标内容。

## 尚未签收

保留 G2 独立 QA、完整系统镜像及 G4 Pixel 9 双口径实测和四类故障回滚。需使用同一操作、同一设备、同一起止点，每种条件至少 20 次，另核对目标点击成功、整包重载计数和原任务持续运行。还需交叉验证两轮真实任务、Notebook 核验来源、持续输入、音频、断电恢复和七天日用。当前开发包会在覆盖安装时影响热更新槽，保留原槽和用户数据的条件落实前不要直接覆盖现用手机。
