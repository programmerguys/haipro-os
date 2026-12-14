# HaiPro OS 全系统热重载 v2.0：执行契约（单一事实源）

> 状态：**生效中**。基线 tag `baseline/pre-hot-reload-v2` 指向 `cb3ce802`（origin/main，2026-12-09），目标基线为 **Android 17（LineageOS 24.0 / API 37）+ GKI 6.1**。
> 本文件是 v2.0 终审版落地执行的**唯一事实源**：闸门、红线、里程碑 DoD、指标口径和进度表都以这里为准。
> 每个微里程碑合并后，由该里程碑的 PR 更新本文件的 [状态追踪表](#5-状态追踪表)（PR 号、合并 SHA、真机实测数据）。
> 与本文冲突的口头约定、聊天记录或旧文档一律以本文为准；要改规则，先改本文件，并在同一个 PR 里说明理由。

## 1. 五道执行硬闸门

每个微里程碑都要依次通过这五道闸门，缺一道就不算完成。

| # | 闸门 | 硬性要求 | 怎么判定通过 |
| --- | --- | --- | --- |
| G1 | **单一事实源** | 目标、DoD、指标口径和状态只记在本文件里。PR 描述只引用里程碑编号，不能另起一套定义。 | PR 改了状态表；DoD 措辞与本文一致 |
| G2 | **微里程碑单 PR + 独立 QA** | 一个微里程碑对应一个 PR，作者不能自己合并。必须有一位不是作者的 QA（人或独立 Agent）按 DoD 逐条复核，并在 PR 里留下复核记录。 | PR 里有 QA 复核评论；作者没有自己合并 |
| G3 | **先装安全带** | 任何会改变 JS 或原生加载路径的改动，都要在 M1.1 的 A/B 槽 + 3 s Watchdog + 毒包熔断已经合入**之后**再做。安全带默认对新功能生效，不留绕过开关（`hot_slots/disabled` 这类运维熔断开关除外，它只能退回 APK 内置包）。 | 依赖 M1.1 已合入；新路径经过 `HotBundleSlotManager` |
| G4 | **真机双口径 Benchmark + 毒包演练** | 性能结论只认 Pixel 9 真机数据。同时报 **Commit 口径**和 **Photon 口径**（定义见 §4.1），给出 p50/p95，样本数 ≥ 20。涉及加载路径的里程碑必须做毒包演练（§4.3），全部自动回滚才算过。模拟器和 JVM 测试只能说明逻辑正确，不能当性能证据。 | PR 附原始数据文件与采集命令；有毒包演练日志 |
| G5 | **离线自保 + 断点续传** | 没有网络、下载中断、断电或进程被杀的时候，设备要始终能用 `last_good` 或 APK 内置包启动。任何下载都必须能断点续传，只认已验签的完整包。 | 用截断、校验失败和断电恢复验证，按 §8 不做断网试验，AI 按正常联网使用验收 |

## 2. 七条红线禁令

这七条经过五路红队证伪，**任何里程碑都不能碰**。评审时只要发现违反任意一条，直接打回。

1. **禁止双 `ReactHost` 阴影预热。** 全应用只保留一个 `TakuReactHost`，热重载只用 `reload()` 原地重建实例。
2. **禁止把 `react-refresh` Fork 生产化。** Fast Refresh 只用于开发态，生产热更以整包为单位。
3. **禁止停 1 帧续跑 Reanimated Worklet。** 只要有动画在跑，就必须先 `cancelAnimation` 并清理 `UIRuntime`，然后才能切包。
4. **禁止用 `memfd_create` 加载 `.hbc`**（它和 fs-verity 冲突）；**禁止在热路径上临时创建 ADPF** 会话。
5. **禁止开发态 `hermesc-daemon`，禁止重写 QUIC 0-RTT。**
6. **禁止用 eBPF `SK_LOOKUP` / `SO_REUSEPORT` 替代 `broker-mux`** 来切换长连接。
7. **禁止在 Android 上使用 `io_uring` 和全量 `mlock`。**

M1.1 的自查结果：只有一个 ReactHost，回滚时调用的是同一个 host 的 `reload()`；bundle 是普通磁盘文件，由 RN 的 `JSBundleLoader.createFileLoader` 直接读取，不经过 memfd；没有用到 ADPF、io_uring、mlock 或 eBPF。

M1.2 的自查结果：Mac 端没有任何常驻编译进程（没有 `hermesc-daemon`），开发态更新仍走 Metro 现有的 `/hot` WebSocket（没有 QUIC）；Wave 2（PR #134）已将开发态默认转译升级为 Expo 58 内置 `Noxcturnal`（原生 Oxc 工作器，保持默认 `babelTransformerPath` 不触发回退）+ 自适应防抖（单文件保存 0 ms 立即刷出、突发多文件变更 8 ms 合批）+ `update-done` 立即刷新（省去 `require.js` 30 ms 固定等待），原 SWC 转译器保留为显式回退（`HAIPRO_FAST_TRANSFORM=swc`）；Fast Refresh 仍只在开发态生效，生产包 100% 走原版 Babel（红线 2、5）。

M1.3 的自查结果：热切只调用同一个 host 的 `reload()`（`HotCutCoordinator` 的 `reload` 回调 → `HotBundleRuntime.reloadForCut`），拆包两层由同一个 `JSBundleLoader` 先后排进同一个 Hermes runtime，没有第二个 ReactHost，也没有阴影预热（红线 1）；生产热更仍以整包（两层同一签名清单）为单位，没有 `react-refresh` 生产化（红线 2）；切包前 `HotCutAnimationBarrier` 要求 JS 停掉所有登记的动画并等两帧排空，有手势或 JS 无应答就推迟，不存在“停 1 帧续跑”（红线 3）；`.hbc` 是落盘文件，补丁还原写普通文件并 fsync 后交给 fs-verity，预热已由 PR #132 升级为 64 KiB 复用缓冲顺序 `read()`（消除 `mmap` `SIGBUS` 与 VMA 泄漏），全程没有 `memfd_create`、`mlock`，也没有创建 ADPF 会话（红线 4、7）；没有 `hermesc-daemon`、QUIC、eBPF、`io_uring`（红线 5、6、7）。

## 3. 四阶段十二个微里程碑

指标列里的数值是**目标**。每关的真机实测值填到 §5。M1.2 及以后各关的 DoD 是本契约当前的约束版本，开工前如需调整，先改本文件。

> 变更记录（2026-12-09，M1.2 PR）：开发态无线 HMR 极速化插入为 **M1.2**；原 M1.2「签名发布链路」顺延为 **M1.5**，范围、DoD 和目标指标一字未改。理由：开发态 HMR 只改 Debug 包和 Mac 端开发服务器，不碰生产 JS/原生加载路径，也不依赖签名链路；先缩短开发回路，后续各关的上机迭代都会受益。M1.3/M1.4 编号不变。
>
> 变更记录（2026-12-09，M1.3 PR）：L2 生产态单 VM 拆包热更插入为 **M1.3**；原 M1.3「真机毒包演练 + 基线」顺延为 **M1.4**，原 M1.4「离线自保 + 断点续传」顺延为 **M1.5**，原 M1.5「签名发布链路」顺延为 **M1.6**，三者的范围、DoD 和目标指标一字未改（只把 M2.3 对比基线的引用改成 M1.4）。理由：拆包构建链、KB 级差分与端侧还原决定了后面所有上机演练实际推送的是什么包，先在主机侧把格式、验签和还原逻辑定下来，真机轮（M1.4 起）就能一次性演练拆包 + 补丁 + 毒包，不必再换一遍包格式。M1.3 同时落下 M2.x 要用的端侧积木（`HotCutAnimationBarrier` 落实红线 3、`HotCutStateSnapshot` 是 M2.2 的存储、`HotBundlePrewarmer` 是 M2.3 的预热机制），但 M2.1–M2.3 的 DoD 和真机指标不变，仍由各自的里程碑验收。

### 阶段 1：安全底座

| 里程碑 | 范围 | DoD（全部满足才算完成） | 目标指标 |
| --- | --- | --- | --- |
| **M1.1** 执行契约 + 安全带 | 本文件；`baseline/pre-hot-reload-v2` tag；TakuAgent 原生层的 A/B 双槽（`HotBundleSlotManager`）、Ed25519 + SHA-256 + `rollback_index` + `min_abi` 验签（`HotBundleVerifier`）、fs-verity 封存、3 s Watchdog + 毒包熔断（`HotBundleWatchdog`）、JS 首帧心跳、root-only 演练 inbox、签名工具 `hot-bundle-publish.py` | ① tag 已推到 origin；② 没有信任密钥时，每次启动都 100% 使用 APK 内置包（零破坏）；③ 单测覆盖：A↔B 切换、验签失败拒收、`rollback_index` 降级拒收、3 s 超时回滚 + 拉黑、30 s 窗口内连崩 2 次熔断、双槽都坏时退回黄金包、断电原子性、并发不丢更新；④ Gradle 与 JS 全量测试全绿；⑤ 独立 QA 复核 | 启动解析开销：fs-verity 已封存时 ≤ 5 ms，未封存时对 10 MB bundle 全量 SHA-256 ≤ 60 ms；Watchdog 判定 = 3000 ms ± 1 帧 |
| **M1.2** 开发态无线 HMR 极速化 | Debug 包前台持有 `WIFI_MODE_FULL_LOW_LATENCY` WifiLock（`DevWifiLowLatencyController`，`WAKE_LOCK` 只在 debug manifest 声明）；开发态默认启用 Expo 58 内置 `Noxcturnal` 原生 Oxc 工作器（`scripts/metro-transform-mode.cjs` + `app.config.js`，保留原 SWC 自定义 `babelTransformerPath` 为 `HAIPRO_FAST_TRANSFORM=swc` 显式回退，生产 100% 原版 Babel）；Metro HMR 自适应防抖（`scripts/metro-hmr-debounce.cjs`：单文件保存 0 ms 立即刷出，突发多文件变更 8 ms 合批）；开发态 `update-done` 立即刷新（`src/native/hmrFastRefresh.ts`，消除 `require.js` 30 ms 等待）；App 内 HMR 测速探针（`src/native/hmrProbe.ts`） | ① Release 包零持锁、零 WifiManager 调用，Debug 包锁随前台 Activity acquire/release，缺权限或 `WifiManager == null` 时降级不崩溃（Kotlin 单测）；② 仅开发态启用快轨（默认 Expo 58 `Noxcturnal`，显式 `HAIPRO_FAST_TRANSFORM=swc` 切回 SWC），生产/CI 100% 走原版 Babel，`HAIPRO_FAST_TRANSFORM=0` / `HAIPRO_NOXCTURNAL=0` 一键纯 Babel；显式要求快轨却缺依赖时启动即报错；③ 经 Expo transform worker 全流程，依赖集合与 React Refresh 注册一致；④ 自适应防抖只改 Metro 真实存在的调用点，并做版本与源码形态校验，不写无效配置字段；⑤ 本地单文件转译微基准与 Mac 端写盘→HMR update 测速入库（§4.4）；⑥ 真机按 §4.4 采集 HMR Commit/Frame（n ≥ 20，p50/p95），开/关低延迟锁各一组；⑦ 独立 QA 复核 | 单文件转译（典型业务 `.tsx`）≥ 3×；Mac 写盘→HMR update p50 ≤ 50 ms（典型业务文件）；真机开锁后 HMR Frame 的 p95−p50 抖动比关锁时下降 |
| **M1.3** L2 生产态单 VM 拆包热更 | 2 层静态拆包（`scripts/split-bundle.cjs` + `scripts/build-split-hbc.cjs`：同一 Metro 图序列化两次，`vendor.hbc` = prelude/polyfills/`node_modules`，`app.hbc` = 一方模块 + `__r`；模块 ID = 位置无关路径键的 FNV-1a，按层分段）；HPD1 差分（`flavors/haipro/ota/hpdiff.py` / `HotBundleDelta.kt`）+ `hermesc -base-bytecode` 双编译择小；签名清单 v2 `haipro.hot-bundle/2`（`hot-bundle-publish.py sign-split` / `verify-split`）；端侧 `HotBundlePrewarmer`（还原 → SHA-256 + Ed25519 → fs-verity → 页缓存预热）、`HotBundleSplitLoader`、`HotCutCoordinator` + `HotCutAnimationBarrier` + `SurfaceLazyInvalidationRegistry` + `HotCutStateSnapshot`；JS `src/native/hotCut.ts` | ① 未设 `HAIPRO_SPLIT_LAYER` 时 APK 包的序列化方式（Metro 顺序模块 ID、Expo serializer）不变，没有信任密钥时端侧零行为变化（不装 loader、不建快照文件、JS 不改 `Animated`）；② 两层链接检查通过（每个模块 ID 唯一且落在本层分段，每个依赖和 `__r` 目标恰好由一层定义），相同 JS 编译出相同 `.hbc`；③ 补丁与每层文件的 SHA-256 都在签名 payload 里，补丁绑定 base 与结果摘要；损坏补丁、摘要不符、缺 base、布局混用一律拒收且不留残留；未变的 vendor 以 `reuse` 硬链接（保持 fs-verity 封印）；④ 还原、验签、封存、预热全部在后台完成，热切只从 COMMITTED + pending 起跳，经动画屏障（无动画静跳 / 有动画 `stop`·`cancelAnimation` 后等 2 帧 / 有手势或无应答推迟）后走 M1.1 的 `resolveForLaunch` → TRIAL → 3 s Watchdog，同一 ReactHost `reload()`；⑤ 离屏 Surface 只打脏标记，唤醒时按需重建；⑥ 状态快照按键细粒度读写，单值 ≤ 16 KB，超限拒收，崩溃撕裂的尾记录丢弃；⑦ Kotlin / JS / Python 单测与本地差分基准入库（§4.5）；⑧ 真机按 §4.1 采集热切 Commit/Photon（n ≥ 20，p50/p95）、拆包加载顺序与预热收益；⑨ 独立 QA 复核 | 单行改动补丁 ≤ 16 KB；无动画热切 Commit p50 ≤ 400 ms、Photon p50 ≤ 500 ms（同 M2.1）；屏障静跳 ≤ 2 ms、强清 ≤ 2 帧；快照恢复 ≤ 2 ms |
| **M1.4** 真机毒包演练 + 基线 | 4 类毒包：`withhold-commit`、`crash-early`、篡改字节、降级重放；采集冷启动 Commit/Photon 基线 | ① 4 类毒包在 Pixel 9 上都自动回到 `last_good` 或黄金包，坏 build 进入 `quarantine.list`；② 不出现启动死循环；③ 基线数据（n ≥ 20，p50/p95）入库 | 回滚后首帧（Photon）≤ 3 s + 一次冷 reload |
| **M1.5** 离线自保 + 断点续传 | HTTP Range 续传，下载暂存区原子提交，断网和断电恢复 | ① 下载在任意字节处中断都能续传，完成后验签结果一致；② 更新包不可用时能从 `last_good` 或内置包启动；③ 故障注入覆盖截断、重复、乱序和断电 | 续传额外开销 ≤ 1 个 RTT |
| **M1.6** 签名发布链路 | `ota/apply` 新增 `jsBundle` 组件，Mac 端 `ota-publish` / `ota-serve` 产出 hot-bundle 清单；trust.json 随 APK 资产或 `/system_ext` 下发；`rollbackFloor` 移到 JS 写不到的位置（broker 托管） | ① Mac 发布 → 手机拉取 → stage → 冷启动 TRIAL → commit 全链路在真机跑通；② 远程推送永远不能降级；③ trust 只从只读位置加载（有测试证明）；④ floor 被篡改后仍会拒收旧包 | 发布到 stage 完成 ≤ 1 个 poll 周期 + 下载时间 |

### 阶段 2：进程内温重载

| 里程碑 | 范围 | DoD | 目标指标 |
| --- | --- | --- | --- |
| **M2.1** 单 Host 原地 reload | 已 commit 的新包不用重启进程，直接调用同一 `TakuReactHost.reload()` 生效；切包前对动画执行 `cancelAnimation` 并清理 `UIRuntime`（红线 3） | ① 全程只有一个 ReactHost（有测试证明）；② 动画中切包不崩溃，也没有残留 worklet；③ reload 后 3 s 内没收到 commit 照样回滚 | 温重载 Commit p50 ≤ 400 ms / p95 ≤ 800 ms；Photon p50 ≤ 500 ms |
| **M2.2** 会话状态保持 | reload 前后保留导航栈、草稿和滚动位置（快照 + 恢复） | ① 正在输入的草稿、当前会话、面板路由在 reload 后保持不变；② 快照损坏时安全丢弃，不阻塞启动 | 恢复开销 ≤ 50 ms |
| **M2.3** HBC 预编译 + 页缓存预热 | 发布时预编译 `.hbc`，stage 后用 `posix_fadvise(WILLNEED)` 或顺序读预热（不用 `mlock`，不用 memfd，红线 4、7） | ① 加载的是 fs-verity 封存过的磁盘文件；② 预热失败不影响正确性 | 冷 reload 中 bundle 加载段 p50 降低 ≥ 30%（对比 M1.4 基线） |

### 阶段 3：长连接与系统组件联动

| 里程碑 | 范围 | DoD | 目标指标 |
| --- | --- | --- | --- |
| **M3.1** broker-mux 长连接无感切换 | reload 期间，broker 侧的会话与流由 `broker-mux` 托管，JS 重连后续上（不使用 eBPF / `SO_REUSEPORT`，红线 6） | ① reload 前后进行中的会话流不丢消息、不重复；② broker 重启时降级为普通重连 | reload 期间消息延迟增量 p95 ≤ 1 s |
| **M3.2** 组合发布与组合回滚 | Broker jar、Assistant APK、JS bundle 作为一个原子版本组发布和回滚（复用 `min_abi` 门禁） | ① 版本组中任一组件回滚时，整组回到上一个一致版本；② ABI 不匹配时拒绝组合 | 组合回滚 ≤ 1 次 broker 重启 + 1 次 reload |

### 阶段 4：收口

| 里程碑 | 范围 | DoD | 目标指标 |
| --- | --- | --- | --- |
| **M4.1** 全系统热重载 GA | 通道与灰度、遥测（回滚原因分布）、运维手册、文档收口 | ① 连续 7 天真机日常使用中没有误回滚；② 所有回滚都有原因码和 build_id；③ 运维手册覆盖熔断开关、手动回滚和清理隔离名单 | 温重载 SLO：Photon p95 ≤ 800 ms；误回滚率 0 |

## 4. 口径与演练定义

### 4.1 双口径

- **Commit 口径**：从触发切包（冷启动 `getJSBundleFile` 或 `reload()` 调用）开始，到 JS 调用 `hotBundleCommitReady()` 为止。这个时间点是根组件 commit 之后的下一个 `requestAnimationFrame`。原生侧打印 `HotBundle` logcat 时间戳。
- **Photon 口径**：从同一个起点开始，到新包的第一帧真正上屏为止。取 SurfaceFlinger / `dumpsys gfxinfo framestats` 的 present 时间；有条件时用高速摄像交叉校验。
- 两种口径都要报 p50 和 p95，n ≥ 20，并注明设备、ROM、电量、温度和是否已经过 fs-verity 封存。

### 4.2 安全带状态机（M1.1 实现）

```
            stage(验签+SHA+floor+abi)             冷启动
 COMMITTED ─────────────────────────► pending ─────────► TRIAL ──commitReady()≤3000ms──► COMMITTED (floor↑)
     ▲                                                     │
     │        超时 / TRIAL 内崩溃 / 上次 TRIAL 已上屏未 commit 就死亡
     └──────── 回滚：last_good → 另一个曾 commit 的槽 → APK 黄金包，坏 build_id 写入 quarantine.list
 已 COMMITTED 的 build：30 s 早夭窗口内连续崩 2 次 → 同样回滚并拉黑
```

- 目录：`/data/user/0/org.agentos.agent/files/hot_slots/{slot_a,slot_b}/{index.android.bundle,manifest.json}`、`active_slot.json`（temp + fsync + rename + 目录 fsync）、`quarantine.list`、`disabled`（运维熔断）、`.lock`（跨进程锁）。
- 信任锚只从只读位置加载：APK 资产 `hot-bundle/trust.json`，或 `/system_ext/etc/haipro/hot-bundle-trust.json`、`/product/etc/haipro/hot-bundle-trust.json`。没有信任锚时功能完全不生效，连目录都不会创建。
- Watchdog 只在承载 React 的 Activity（`ReactActivity` / `DefaultHardwareBackBtnHandler`，或实现 `HotBundleReactHostActivity` 标记）真正显示该包时才开始计时；纯原生页面（如 `ServiceSetupActivity`、`MenuReviewActivity`）和 headless JS 不产生 JS 首帧，不计入。最后一个 React Activity 暂停/停止/销毁时取消计时，回到前台重新给满 3000 ms。arm / disarm / commit 走独立的轻量线程，不排在收件箱拷贝或热切后面，过期代际（`launchAt`）的 arm 直接丢弃。
- `hotBundleCommitReady()` 只接受 TRIAL、且 React Native 确实加载了的那次启动；React Activity 还没 resume 时先挂起，等其首帧后再提交；状态落盘（fsync）不在 JS 线程上执行。
- `reload()` 的 Task 出错（回滚或热切）时，本进程改用 APK 黄金包再 reload 一次；仍失败则打 error 日志，不会静默白屏。
- `manifest.json` 读取前先查大小（≤ 64 KB），读取本身有上限，并拒绝符号链接（文件与所在目录，包括 `hot_inbox/`）；启动解析路径上任何 `Throwable` 都降级到 APK 包。`minAbi` / `rollbackIndex` / 各 size 只接受范围内的 JSON 整数，不做截断。
- fs-verity：通过 `FileIntegrityManager.setupFsVerity` / `getFsVerityDigest` 反射调用。公开 SDK 36/37 不包含这两个方法；如果被拒（隐藏 API 策略、文件系统或内核不支持），只打印降级日志，启动时改为全量校验 SHA-256。是否需要 ROM 侧豁免或 JNI ioctl，留到 M1.4 用真机结论决定。
- 已知限制（后续里程碑处理）：`rollbackFloor` 目前存放在 JS 能写到的 app 私有目录（M1.6 迁走）；已 commit 的 build 发生原生崩溃（非 Java/JS 异常）时，不计入早夭计数。

### 4.3 毒包演练（M1.1 提供接口，M1.4 在真机执行）

1. 签名：`python3 flavors/haipro/ota/hot-bundle-publish.py sign --signing-key <密钥> --bundle <bundle> --build-id <id> --rollback-index <n> --drill withhold-commit|crash-early --out-dir <dir>`。`drill` 字段在签名 payload 里，只有持有者密钥能产出。
2. 信任：`hot-bundle-publish.py trust --signing-key <密钥>` 输出 trust.json（只含公钥），再放进只读位置。
3. 投递：`hot-bundle-publish.py drill-commands --out-dir <dir> --serial <serial>` 打印 adb root 命令。包会被放进 root-only 的 `files/hot_inbox/`，第一次冷启动时 stage，第二次冷启动进入 TRIAL。
4. 观察：`adb logcat -s HotBundle`，`active_slot.json`、`quarantine.list`、`hot_inbox/last_result.json`；在 JS 里调用 `TakuAgent.hotBundleStatus()`。
5. 期望：`withhold-commit` 在 3000 ms 时回滚，回滚后同一个 ReactHost 执行 `reload()`，加载 `last_good`，该 build 进入 quarantine；`crash-early` 在 commit 1.5 s 后崩溃，连续两次后熔断。

### 4.4 开发态 HMR 口径与测速（M1.2）

开发态回路分成两段，各自有采集工具；两段都只用于开发态，生产包不经过其中任何一段。

- **Mac 段**（写盘 → Metro 推出 `update`）：FS 事件（macOS 无 watchman 时为 `fs.watch`/FSEvents，实测 p50 11.6 ms、p95 12.9 ms，JS 层没有可调参数）+ 自适应 HMR 合批（Metro 0.87 `HmrServer` 原写死 `debounceAsyncQueue(…, 50)`，现由 `scripts/metro-hmr-debounce.cjs` 改为单文件保存 0 ms 立即刷出、突发多文件变更按 `HAIPRO_HMR_DEBOUNCE_MS` 默认 8 ms 合批，`=50` 恢复原值）+ 单文件转译（Wave 2 已升级为 Expo 58 内置 `Noxcturnal` 原生 Oxc 工作器，`HAIPRO_FAST_TRANSFORM=swc` 可显式回退至 M1.2 SWC 转译器，`=0` 恢复纯 Babel）+ Metro 自身的依赖收集与序列化。采集：`node scripts/bench-hmr-server.cjs --port <metro端口> --file <业务文件> --samples 20`（需要先用待测环境变量启动 `expo start`）。
- **手机段**（收到更新 → JS Commit → 下一帧）：`src/native/hmrProbe.ts` 在 `__DEV__` 下包装 Metro 的 `__d`（只有热更新会传第 5 个参数 inverseDependencies）和 `__ReactRefresh.performReactRefresh`（内部同步 flush，返回即已 commit），在下一次 `requestAnimationFrame` 回调时打印 `[haipro-hmr-probe] seq= modules= commitMs= frameMs= refreshMs=`，样本保存在 `globalThis.__HAIPRO_HMR_PROBE__.samples`，可调用 `.summary()` 取 p50/p95。Wave 2（`src/native/hmrFastRefresh.ts`）已在开发态监听 HMR `update-done` 立即触发 `performReactRefresh()`，消除 `metro-runtime/require.js` 原有的 30 ms 固定等待（30 ms 后触发的空操作由 `hmrProbe` 自动过滤）。`frameMs` 是 JS 侧的帧代理值；按 §4.1 定义的 Photon 仍以 `dumpsys gfxinfo framestats` 为准。采集：`adb logcat -s ReactNativeJS | grep haipro-hmr-probe`。
- **双轨转译日志**：Metro 每个 worker 线程在一批转译结束后打印一行 `[haipro-fast-transform] pid= tid= burst: … total: rust a/b (x%) avg rust …ms babel …ms fallback n | babel reasons …`；`HAIPRO_FAST_TRANSFORM_STATS=0` 关闭，`HAIPRO_FAST_TRANSFORM_DEBUG=1` 打印每次回退原因。
- **Wi-Fi 低延迟锁**：Debug 包启动时 `adb logcat -s DevWifiLowLatency` 会打印安装日志；锁状态看 `adb shell dumpsys wifi` 里 `WifiLockManager` 一节。真机 A/B 用同一个 Debug 包：关锁组先执行 `adb shell run-as org.agentos.agent touch files/dev_wifi_lock_off` 再重启 App（删除这个文件就恢复）。两组保持 AP、距离和信道不变。

M1.2 本地实测（Apple M4 Pro / macOS 27.2 / Node 26.4，`@swc/core` 1.16.22，Metro 0.87.1，n = 40 次单文件 / n = 20 次 HMR，`--clear` 冷缓存后的热 worker）：

| 测项 | 文件 | Babel 轨 p50 / p95 | M1.2 p50 / p95 | 倍数（p50） |
| --- | --- | --- | --- | --- |
| 单文件转译（仅 `babelTransformerPath` 一步） | `src/components/ReplyMenu.tsx`（7 KB，121 行） | 4.34 / 6.72 ms | 1.31 / 3.99 ms | 3.3× |
| 单文件转译（仅 `babelTransformerPath` 一步） | `src/components/AgentChatScreen.tsx`（136 KB） | 129.33 / 156.50 ms | 29.72 / 34.11 ms | 4.4× |
| 整个 Expo transform worker（转译 + 依赖收集 + 包装 + source map） | `ReplyMenu.tsx` | 6.70 / 9.17 ms | 4.63 / 6.98 ms | 1.4× |
| 整个 Expo transform worker | `AgentChatScreen.tsx` | 171.69 / 211.33 ms | 85.09 / 133.94 ms | 2.0× |
| Mac 段：写盘 → HMR `update`（真实 `expo start`） | `ReplyMenu.tsx` | 98.5 / 113.7 ms | 42.1 / 66.1 ms | 2.3× |
| Mac 段：写盘 → HMR `update`（真实 `expo start`） | `AgentChatScreen.tsx` | 282.2 / 351.7 ms | 158.5 / 210.6 ms | 1.8× |

拆分对照（`ReplyMenu.tsx`，写盘 → `update` p50/p95）：只换 Rust 轨、合批仍 50 ms 时为 97.9 / 113.8 ms；只把合批降到 8 ms 时为 66.2 / 74.8 ms；小文件的收益主要来自合批，大文件两者都有贡献。冷启动整包构建（2044 个模块，约 80% 来自 `node_modules`，必走 Babel）两种配置都是 2.6–2.8 s，没有变化。复现：`node scripts/bench-metro-fast-transformer.cjs` 和上面的 `bench-hmr-server.cjs`。

双轨等价性（301 个一方 `.ts/.tsx` 文件，经 Expo transform worker 全流程）：299 个命中 Rust 轨（另外 1 个因 `process.env`、1 个因 async generator 回退 Babel）；依赖集合 301/301 一致；React Refresh 注册出现在完全相同的 113 个文件里。已知且接受的差异，都只出现在开发态包里：Rust 轨用 React 的开发态 JSX 运行时（`jsxDEV`，来自 `react/jsx-dev-runtime`，SWC 只在 development 模式下生成 Refresh 注册），Babel 轨用 `jsx()`；开发态栈帧的函数名对 JSX 内联回调显示为 `_jsxDEV$argument_1.onPress`，而 Babel 轨显示为 `Pressable.props.onPress`（Babel 在 JSX 编译前生成函数映射）；带初始值的 TS 类字段用赋值语义而不是 define 语义，只有父类同名访问器这种极端情况才会有差别。

block scoping 必须保留：随包的 `hermesc` 默认关闭 `-Xes6-block-scoping`，`for (let i…)` 里的闭包会共享同一个绑定（IR 已确认），所以 Rust 轨和 Babel 轨一样把 `let`/`const` 降级为 `var`（SWC `env.include: transform-block-scoping`）。

### 4.5 L2 拆包热更口径与本地基准（M1.3）

**包格式。** 一个 build = 同一签名清单（`haipro.hot-bundle/2`，layout `split-hbc`）下的两层：`vendor.hbc`（Metro prelude、polyfills、全部 `node_modules` 模块和 Expo 的 `\0` 虚拟 shim，只定义不运行）与 `app.hbc`（一方模块和 `__r` 运行语句）。两层从同一个 Metro 图各序列化一次（`HAIPRO_SPLIT_LAYER=vendor|app`），模块 ID = `LAYER_BASE + (FNV-1a(路径键) & 0x3fffffff)`：路径键对 `node_modules` 取 `node_modules/` 之后的部分，对一方文件取相对项目根的路径，所以换 checkout、worktree 或软链的 `node_modules` 都得到同一个 ID；vendor 落在 `[0, 2^30)`，app 落在 `[2^30, 2^31)`，两层永不相撞，同层碰撞确定性地改用 `键#1` 重哈希并在构建清单里报告。每次构建都做链接检查：每个模块 ID 唯一且落在本层分段，每个依赖和 `__r` 目标恰好由一层定义。当前唯一一条 vendor → app 的边是 expo-router 的 `_ctx.js` → `src/app?ctx=…`，它的 ID 由路径键决定，只要路由目录配置不变就不变。

**补丁。** HPD1 = bsdiff 的“复制加差 / 追加 / 寻址”三元组 + zlib 三个流，头部绑定 base 与结果的大小和 SHA-256；清单为每个补丁签名它自己的 SHA-256 和大小，所以损坏的下载在解释任何字节之前就被拒收。端侧（`HotBundleDelta`）对每个三元组做越界检查，解压大小设上限，结果必须同时等于补丁头和签名清单里的摘要。vendor 字节不变时签 `reuse`，端侧硬链接已提交槽里的同一文件（同一 inode，fs-verity 封印保留）。发布端对 app 层编译两次（普通编译和 `-base-bytecode=<上一版 app.hbc>`），两者都是同一源码的合法编译，哪个补丁小就把哪个作为规范的 `app.hbc` 签进清单。

**发现（本单实测，影响后续所有里程碑）：**

1. `hermesc` 会把输入文件路径写进字节码，同一份 JS 从不同目录编译出的 `.hbc` 不同（大小差恰好等于目录名长度差）。构建脚本一律在输出目录里用固定文件名编译；修正后未改的 vendor 在多次构建间逐字节相同。
2. `-base-bytecode` 不是总更小：数值类改动（字符串表不变）普通编译的补丁更小（2,574 B 对 5,198 B）；新增字符串的改动普通编译会让后面的字符串 ID 全部挪位（150,923 B），钉住字符串表后只剩 5,975 B。所以发布端双编译择小，而不是固定一种。
3. 拆层本身也有收益：同样两处改动，单包 `.hbc` 的最好补丁是 6,511 B / 19,335 B，拆层后是 2,574 B / 5,975 B。

**本地基准**（Apple M4 Pro / macOS 27.2 / Node 26.4，hermesc 随 RN 0.88.1，Metro 0.87.3 热缓存；`node scripts/bench-split-hbc.cjs`，对 `src/components/ReplyMenu.tsx` 各改 1 行，改完自动还原）：

| 改动（1 行 TSX） | 全量单包 `.hbc` | vendor / app `.hbc` | 单包最好补丁（普通 / base-bytecode） | app 补丁（普通 / base-bytecode） | 手机实际下载 | 压缩比 |
| --- | --- | --- | --- | --- | --- | --- |
| `duration: 220` → `240`（数值） | 6,491,910 B | 4,048,109（未变，`reuse`）/ 2,446,461 B | 6,511 / 13,888 B | **2,574** / 5,198 B | **2,574 B**（`app.hbc.hpd1`） | 1/2,522 |
| `key: 'done'` → `'dismissMenuNow'`（新字符串） | 6,491,941 B | 4,048,109（未变，`reuse`）/ 2,446,485 B | 328,392 / 19,335 B | 150,923 / **5,975** B | **5,975 B** | 1/1,086 |

构建耗时（同一组运行，ms）：一次热更 = Metro vendor 1,391–1,416 + Metro app 1,390–1,420 + hermesc app 1,751–1,809 + hermesc app（base-bytecode）1,764–1,770 + `sign-split`（含两次差分和签名）674–1,301 ≈ 7.0–7.6 s；vendor JS 未变时直接复用上一版 `vendor.hbc`，省掉 vendor 编译 3,199 ms。作为对照，全量单包 = Metro 1,404–1,430 + hermesc 5,174–5,427 ms。差分本身（Python，app 层约 2.4 MB）270–905 ms；端侧还原是线性的一次读 base、一次写结果。端侧快照：JVM 上重开 mmap 日志并读出草稿 0.054 ms（真机目标 ≤ 2 ms，待测）。

复现：`node scripts/build-split-hbc.cjs --out DIR [--base 上一版DIR] [--full]`；`python3 flavors/haipro/ota/hot-bundle-publish.py sign-split --signing-key K --vendor DIR/vendor.hbc --app DIR/app.hbc --app-alt DIR/app.base.hbc --base-dir 上一版签名目录 --build-id ID --rollback-index N --out-dir OUT`；`… verify-split --trust trust.json --dir OUT/delta --base-dir 上一版签名目录`；`… drill-commands --out-dir OUT/delta` 打印把补丁投进 root-only inbox 的 adb 命令（inbox 现在同时接受单包和拆包补丁，经 `HotBundlePrewarmer` 暂存并预热）。

**端侧热切口径。** `HotCutTimeline` 从 `TakuAgent.hotBundleHotCut()` 被受理（`trigger`）开始打点：`barrier`（屏障返回）→ `reload`（同一 host `reload()` 发出）→ `commit`（JS `hotBundleCommitReady()`，即 §4.1 的 Commit 口径）→ `frame`（commit 之后的第一个 Choreographer 帧回调，作为端上 Photon 代理）。logcat 一行：`adb logcat -s HotBundle | grep hot-cut`；`hotBundleStatus()` 的 `hotCut` 字段给出同样的毫秒值。Photon 仍以 `dumpsys gfxinfo framestats` 对齐 `trigger` 时间为准。

**真机轮需要确认、本单没有验证的事（不碰手机）：**

- 拆包加载顺序：`HotBundleSplitLoader` 在一次 `loadScript` 调用里先后排入 vendor 和 app 两个 `loadScriptFromFile`；RN 在每个脚本之后 flush 缓冲的调用（含 surface 启动），按 RuntimeScheduler 的先进先出，这些调用排在已入队的 app 层之后。这是读 RN 0.88 源码（`ReactInstance::loadScript`）得出的结论，需要真机冷启动和热切各确认一次。
- 动态 loader 通过 ExpoReactHostDelegate 的 `_jsBundleLoader` 反射安装（expo-dev-launcher 用同一个字段）；安装失败时拆包槽在该进程里一律视为不可启动，只跑 APK 包，不回滚也不拉黑，`hotBundleStatus().splitLoader` 显示是否安装成功。
- `SurfaceLazyInvalidationRegistry` 已经接进协调器，但 Taku Home 的 `ReactCardPool` 还没有实现 `SurfaceController`（taku-home 与 taku-agent 之间没有模块依赖），所以目前离屏卡片在 reload 时仍由 RN 一起重启；接上之前“只重挂前台 1 壳”只在单测里成立。
- JS 侧草稿、滚动和当前会话还没有写进 `hotCutState`（只提供了 API 和 Kotlin 存储）；`src/` 里目前没有 Reanimated 用法，RN `Animated` 的 `timing`/`spring`/`decay`/`loop` 由 `instrumentAnimated` 自动登记。两者都只在信任密钥存在时安装。
- 热更包里新增的图片资源仍然无法显示（文件 loader 的 `scriptURL` 不是 `file://`，RN 从 APK 资源解析图片）。这是 M1.1 起就有的限制，本单没有改变。

## 5. 状态追踪表

每关合并后由该关的 PR 更新这张表。真机数据填 p50/p95（n）；还没测的填「—」。

| 里程碑 | 状态 | PR | 合并 SHA | 独立 QA | Commit p50/p95 | Photon p50/p95 | 毒包演练 | 备注 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| M1.1 | 已合入 | [#121](https://github.com/programmerguys/haipro-os/pull/121) | `ae057d8f` | 见 #121 | — | — | 接口就绪，真机待 M1.4 | 本单不刷机，避免与 Gemini Live 推包冲突；红队加固见 #127 |
| M1.2 | 已合入 | [#122](https://github.com/programmerguys/haipro-os/pull/122) | `7f3a97e8` | 见 #122 | 真机待测 | 真机待测 | 不涉及（只改开发态，不改生产加载路径） | Mac 实测见 §4.4：单文件转译 3.3–4.4×，写盘→HMR update p50 98.5→42.1 ms；红队加固见 #127 |
| M1.3 | 已合入 | [#124](https://github.com/programmerguys/haipro-os/pull/124) | `bedcecd5` | 见 #124 | 真机待测 | 真机待测 | 真机待测（拆包补丁可经 inbox 投递，见 §4.5） | 本机实测见 §4.5：单行改动补丁 2,574 B（数值）/ 5,975 B（新字符串），全量单包 6,491,910 B；未变 vendor 逐字节复用；红队加固与 64 KiB 顺序 `read()` 预热升级见 #132 |
| M1.4 | 已合入（Wave 1） | [#126](https://github.com/programmerguys/haipro-os/pull/126) | `7a888539` | 见 #126 | 真机待测 | 真机待测 | 真机待测 | 原生 -1 页壳（`TakuSurfaceBroker` + `SurfaceControlViewHost` + 固定 60px 模糊 + `ImeFocusProxy`）；真机毒包演练与基线留待上机轮 |
| M1.5 | 未开始 | — | — | — | — | — | — | 离线自保 + 断点续传（待 Wave 2/上机轮） |
| M1.6 | 未开始 | — | — | — | — | — | — | 签名发布链路（待 Wave 2/上机轮） |
| M2.1 | 已合入（Wave 1） | [#128](https://github.com/programmerguys/haipro-os/pull/128) | `e4d9dce2` | 见 #128 | 真机待测 | 真机待测 | 真机待测 | L1 GenUI AST 通道（`haipro.genui-ast/1` 二进制补丁、Kotlin 补丁引擎与原生渲染器） |
| M2.2 | 已合入（Wave 1） | [#123](https://github.com/programmerguys/haipro-os/pull/123) | `f1adee5a` | 见 #123 | 真机待测 | 真机待测 | 不涉及（broker 侧） | `broker-mux` + `haipro-supervisor` 零丢包热切、RCU 规则束、`tunnel_epoch` MBB；红队 C 加固见 #131 |
| M2.3 | 已合入（Wave 1） | [#125](https://github.com/programmerguys/haipro-os/pull/125) | `96302ada` | 见 #125 | — | — | 不涉及（开发 CLI） | `haipro dev --hot` & `haipro ship --hot` 智能 Git 路由 CLI |
| M3.1 | 已合入（Wave 1） | [#133](https://github.com/programmerguys/haipro-os/pull/133) | `cffdff95` | 见 #133 | 真机待测 | 真机待测 | 真机待测 | 单 `ReactHost` 承载五壳（`FiveShellSurfacePool`） |
| M3.2 | 已合入（Wave 1） | [#129](https://github.com/programmerguys/haipro-os/pull/129) | `f1ce6b1c` | 见 #129 | 真机待测 | 真机待测 | 不涉及（音频层） | `AudioIoShim`：Live Talk、听写与视觉在热切期间不中断 |
| M4.1 | 已合入（Wave 1） | [#130](https://github.com/programmerguys/haipro-os/pull/130) | `c33bad69` | 见 #130 | 真机待测 | 真机待测 | 真机待测 | 私有 Custom APEX 骨架 + 无线 OverlayFS 增量同步 |
| 红队 A+B | 已合入 | [#127](https://github.com/programmerguys/haipro-os/pull/127) | `1d9d3d81` | 见 #127 | — | — | — | M1.1 / M1.2 红队 P0/P1 加固 + M1.3 ctrl-stream 上限 |
| 红队 C | 已合入 | [#131](https://github.com/programmerguys/haipro-os/pull/131) | `0c6689ff` | 见 #131 | — | — | — | M2.2（`hotcut`/`connect`/`broker`）红队加固（4 P0 + 5 P1 + 4 P2） |
| 红队 D | 已合入 | [#132](https://github.com/programmerguys/haipro-os/pull/132) | `a9930660` | 见 #132 | — | — | — | M1.3 红队加固（3 P0 + 4 P1 + 3 P2）；预热升级为 64 KiB 复用缓冲顺序 `read()`，消除 `mmap` `SIGBUS` 与 VMA 泄漏 |
| Wave 2-A | 已合入 | [#134](https://github.com/programmerguys/haipro-os/pull/134) | `2481ba11` | — | — | — | — | 契约同步；开发态 Expo 58 内置 `Noxcturnal` Oxc；移除 30 ms 等待；自适应防抖 |
| Wave 2-C | 已合入 | [#135](https://github.com/programmerguys/haipro-os/pull/135) | `94760dc6` | — | — | — | — | L1 原生直达 `GenUiDirectIngress` p50 5.3 µs；`RuleBundleRegistry` 缓存；`DeployAsync` 14 ms；双 App 升级 Android 17 `targetSdk 37` |
| Wave 2-B | 已合入 | [#136](https://github.com/programmerguys/haipro-os/pull/136) | `c881a7ee` | — | — | — | — | `overlay.hbc` 覆盖层；`FileObserver` 免重启自动入槽；10 段 `HotCutTimeline` 埋点 |

2026-12-09 Pixel 9（Android 17 / API 37，`main@c881a7ee`）真机实测：基线拆包 6.50 MB；3 轮单行改动 `overlay.hbc` 16.5 KB（含清单 17.6 KB）免重启热切，PID `18399` 不变、0 崩溃；中位数 Commit 413 ms（最快 392 ms）/ 首帧 463 ms（最快 420 ms）/ 推送完成至首帧 694 ms（最快 652 ms），Mac `hermesc` 6.2–6.3 ms。`RuleBundleRegistry` 5 轮热载：内核重载 0.34–0.87 ms、端到端可见 3.3–7.9 ms（`watching: true`）。毒包演练 3,054 ms Watchdog 回滚，3,160 ms 切回健康 B 槽并写入 `quarantine.list`，重推 `rejected QUARANTINED`；进程存活、0 崩溃、无需人工干预。已清理临时信任锚点，手机恢复 `no-trust`。

## 6. Live-OS 扩展

> 2026-12-10 起生效。Live-OS 把热重载从「TakuAgent 的 JS」扩到系统策略、SystemUI / Launcher3 壳、状态外置和手机本地自进化。设计、PR 切片和每张 PR 的状态见 [`docs/live-os/`](live-os/README.md)；本节只记规则。

**刘海 2026-12-10 拍板（原话）：**「不考虑安全问题，要 100% 允许热重写」「不要加那种保守的安全限制，我们要大胆去实现，做别人做不到的事情！」落到 Live-OS 上是四条：

1. **不设权限环。** 不分「只认发行钥」「Agent 不可改」「只在开发态开放」，也没有审批弹窗。手机上的 Agent、本地进化总线、adb 三个入口对所有热车道权限相同。
2. **签名只用来标记完整性和来源。** 手机用本机生成的设备钥自签，签完即受信。
3. **可靠性只靠自愈。** 3 秒看门狗自动回滚、黄金保底壳、`evolve/` 一键撤销。
4. **保留回滚成立的两个物理条件。** 按 §8 将下述冷路径计为待解决缺口。现阶段实施约束为 结构校验（解析失败的表不生效，旧表继续用）；自愈内核（`PolicyHost` 与内置表、`HotBundleSlotManager` / `HotBundleWatchdog` 与 APK 内置包、`guard.sh` 与黄金副本、OTA 看门狗、账本 `refs/clean`、原生救援磁贴）不在任何热车道的寻址范围里，改它走 APK / ROM 慢车道。

已接受的后果写一次，不做成闸门：网页或消息里的提示注入可以经 Agent 直达输入焦点策略和系统界面代码；回滚能撤销「改坏了」，撤销不了已经发出去的东西。四个写入口都是单点（`LivePolicyBus.put`、`OnDeviceHotPatchService.apply`、`guard.sh cut`、`EvolveLedger.commit`），以后要加闸只改这四处。

**和本契约的关系：**

- 五道闸门照旧适用：G2 作者不自合、独立 QA 逐条复核；G4 性能结论只认 Pixel 9、n ≥ 20、报 p50/p95；凡涉及加载路径都做毒包演练。拍板去掉的是权限闸，不是这五道质量闸。
- 七条红线不动。说明一条：B3 的常驻微链接器（Broker 里的 `MicroLinker`）不是红线 5 说的 `hermesc-daemon`。它只把已编好的模块源码按链接表重写成 `__d(...)` 定义，不编译 Hermes 字节码；手机上本来就没有 `hermesc`。
- 接缝（PR A0）：`haipro` op 的 `policy/*`、`shell/*`、`state/*`、`hotpatch/*`、`evolve/*` 五个动作族经 `LiveOsFamilies` 按类名加载；TakuAgent 侧经 `LiveOsHost` 与 JS 的 `liveOsCall`；主机侧 `haipro live TOOL`；`haipro ship --hot` 的 `shell_warm_cut` 通道（没有壳构建后端时与今天一样以退出码 3 拦截）。之后的 Live-OS PR 只新增文件，不再改本契约以外的共享热文件。
- 状态不写进 §5 的大表：每张 Live-OS PR 写自己的 [`docs/live-os/status/<PR>.md`](live-os/status/README.md)。

## 7. Fusion 扩展

手机版 Fusion Mode（刘海任务三态、侧键就地问答、就地写回、选中文字与分享、负一屏四标签、轮盘与 Mac Agent 军团）沿用本契约的流水线与五道质量闸门，自己的契约、接缝、Token 与每张 PR 的状态都在 [`docs/fusion/`](fusion/README.md)。接缝（FM-0）在 Live-OS 接缝上再挂一层：`haipro` op 的第六个动作族 `fusion/*`（`FusionActions` 按名字加载各组）、`LiveOsHost` 的 `FusionInstaller`、Home 的 `FusionHost` / `FusionSeams`、十个 `fusion.*` 策略口与两格状态，主机侧 `haipro fusion TOOL`；之后的 Fusion PR 只新增文件或只改归自己独占的文件。


## 8. 全系统 100% 热重载

**联网验收。** 按用户 2026-12-14 最新指令，agy 和模型推理可以正常联网。取消断网、拔网和离线推理测试，联网不算能力缺口。G5 继续保护已安装版本、完整性校验、原子提交、断点续传和本地救援。使用受控的无效包、截断数据或状态恢复验证这些属性，不改变设备网络。

2026-12-14 用户明确将整个操作系统纳入目标。对 §6 的范围修订从本节开始生效。既有 G1–G5、七条红线、验签、鉴权、离线恢复与独立 QA 继续生效。固定的 UI 区域、可改参数和已注册端口都不能定义系统边界。

### 8.1 覆盖口径

分母由实际产品的启动、编译、打包、运行与依赖关系共同确定。任何仍需重装、切进程、整包替换共享宿主、重启、刷写的路径均保留缺口。外部固件、供应商实现、第三方程序以及没有源码或无法验证的部分要明确列为未证实。没有完整清单和对应运行证据时不报百分比。文件数、已知端口数、通过测试数均不能代替覆盖率。局部指替换与重绘的粒度，不能限制哪些地方有资格被修改。

一个单元通过需要证明新实现确实执行、旧调用在原版本完成、新调用看见一个已验证的一致版本、进行中的工作与业务状态保留、无关依赖不被重建、故障自动退回健康版本、独立撤销不重放副作用。入口和实现身份必须能从设备核对。每个消费者独立记录。重启后能重新载入仅能证明持久性。数据刷新、表或参数、独立代码、共享宿主整包、进程切换、安装、整机启动和未知分别报告。

| 必查层 | 现存边界与证据 | 要消除的依赖 |
| --- | --- | --- |
| 固件、引导、内核、驱动、HAL、厂商及第三方二进制 | [构建内核](../image/build-kernel.sh)、[镜像实物](../image/verify-artifacts.py)、[清单](../image/manifests/) | 外部签名、模块 ABI、启动期装载和无法举证的部分逐项保留。不可篡改的信任根照常保护 |
| ART、APEX、Framework、system_server、Binder、窗口、输入、权限、音视频 | [系统镜像](../image/README.md)、[显示音频补丁](../image/display-audio/dedicated-display-mute.patch) | 源码补丁进入镜像，不代表运行中能切换。先分离稳定调用边界、状态所有者与可替换实现 |
| 原生库、服务和 Agent | [热切协议](../flavors/haipro/hotcut/README.md)、[实际启动](../image/runtime/start)、[Broker](../system/assistant/broker/org/agentos/lab/TaskBroker.java) | 区分规则变化、测试 worker 与正式进程。长连接、在途任务与去重必须在真实入口实测 |
| SystemUI、Launcher、锁屏、通知、控制中心及岛 | [壳单元](../flavors/haipro/liveos/shell/units.json)、[策略](live-os/policy.md) | 策略表和重启壳进程分别记账。共享源须核对全部消费者及版本，缺少其一不得声称生效 |
| Home、系统工具、应用、资源与交互 | [发布程序](live-os/region-programs.md)、[原生 Home](../system/agent-app/modules/taku-home/README.md) | 任意界面、根布局和原生行为均在范围内。区域程序、整包 React 重载和原生安装分别记账 |
| 热重载、验证和自愈基础设施本身 | §6 的实现目前依赖安装或 ROM。独立故障恢复始终可用 | 先证明有可独立工作的恢复主体、可验证的接管及掉电回退，才可更换旧主体。禁止允许在线程序同时改写当前恢复实现及最后可信副本 |

### 8.2 验收与下一步

- W1 全系统盘点。执行 `scripts/haipro live coverage --check --json --paths`。有目标镜像时传 `--target-files ZIP`。使用 `scripts/haipro live inventory --serial "$SERIAL" --json` 另行核实获准设备的运行清单。独立 CI 任务 `live-os-coverage` 检查源清单一致性与显式提供的证据，退出码零只证明检查项通过。对照实际目标文件和已知构建输入，定位遗漏、共享宿主、冷路径、证据缺失及不可用的发布通道。静态扫描本身不证明已热替换。
- W2 真实系统行为。优先让原本只能重构建的行为进入可受理新代码的路径。至少在两个独立消费场景下复验版本隔离、在途工作、失效代次和回退，区分宿主首次接入与后续更新。
- W3 跨进程和底层。跟踪每一个实际消费者的准备、切换、回执及中途故障。把无法接管的阶段留在本表，不能把未实现的接口或固定示例算作覆盖。
- W4 终局。固定宿主后连续通过三轮独立、多领域的新需求盲测。由手机上的 agy 编程、构建、测试、发布、验证、修改和撤销，覆盖系统行为、应用、交互、跨能力、后台、Agent 和底层。测试者只出题、操作正常入口和采证。改宿主后的复测单列。性能按 G4 报告同设备同效果同起止点的 Commit、Photon 以及交互可用时间，挑战端到端提升 100 倍。任何未证实的必查层或失败项保留为缺口。

### 8.3 2026-12-14 本地核验

| 范围 | 已核实的事实 | 未通过或未覆盖 |
| --- | --- | --- |
| W1 | 本地源码与实际打包关系检查已运行，专用 Pixel 9 的运行清单已只读采集。共享内核的打包目标和漏报测试已接入独立 CI 任务 | 尚无匹配的完整目标文件包，已有 ROM 锁与当前 TakuAgent 源文件集合不一致。未知归属、未部署组件与需整组阻断的路径保留 |
| W1 运行入口 | Pixel 9 部署脚本指向固定 framework JAR，init 声明 root 与 su 域，工程脚本声明 system 与 taku_broker 域。受测设备的 ext4 和 overlay 两层 /system_ext 均只读。增强 OtaSelfTest 后，独立临时进程已在模拟器和 Pixel 9 核对候选包的 agy 调用链与恢复接口，原服务连接和 JAR 保持不变 | 声明与实际执行身份仍需分别核实。未替换正式 JAR，未改启动验证、挂载或 SELinux。正式域对新通道的许可和早期失败独立救援仍缺实证 |
| W2 | TakuAgent 原生服务接入相互独立的 `notifications.order` 和 `livedata.resolve`。隔离设备复验实际排序、数据决策、错误版本自动回退和撤权。Pixel 9 最终宿主上，agy 两次改写数据选择函数。新输入触发 B 版错误后自动回到 A 版，随后 agy 撤销到内置规则，五次读回 PID 均为 12365 | 两次宿主安装单列为冷路径。通知只在隔离模拟器验证，未改 Android 全局通知管理器。全局熔断退役只通过 JVM 测试。未验证任意服务或任意原生代码的热替换 |
| W3 | 新增按请求执行的签名函数和首个消费者 `agy.skillHint`。隔离 Android 17 上用生产 ACP 输入构造代码做了 13 步验证。另用正式 TaskBroker JAR 手工启动，单条 NativeBridge 订阅跨独立客户端换码、异常回退和撤销收到连续 7 个更新。数据服务独立演练、程序冷启动恢复和撤销已分别复测 | 技能目录与主聊天身份在输入测试中由夹具提供。常规 AVD 缺 ROM 启动脚本，订阅演练只创建空会话并改名，未调用模型。尚未在 Pixel 的真实主聊天验证这条路径、在途推理和 750 ms 预算。接入仍需安装 APK 与更换 Broker JAR 并重启进程。整个 Broker、多宿主原子交接和底层代码仍待验证 |
| W3 关联服务 | Android 17 隔离环境内，同一签名函数可同时决定 Taku 通知顺序和数据冲突来源。两服务共用一套版本与回退槽。实测预演拒收、成员互斥、A → B → 新通知触发 B 输出非法来源 → 两项恢复 A → 旧激活令牌拒绝 → 新令牌撤销。另测撤权、重开 Home 后同版恢复和原数据文件不变。损坏签名材料的隔离与健康前版选择已做 JVM 回归 | 同一 TakuAgent 进程中的两项数据决策。恢复时可能短暂使用内置规则。不证明两个进程、独立读操作或屏幕同帧切换。独立程序需先释放所有权，不能直接并组。Pixel 9 尚未授予通知监听，本次未动授权，未部署新版宿主。无真机联动、掉电、手机自主编程盲测或性能结论 |
| W3 跨进程目录 | Pixel 9 主聊天通过设备上现有 agy 生成两版签名代码。Assistant 使用同一版本返回会话顺序，TakuAgent 改变两个测试主题的数据来源。新输入触发非法结果，自动退回 A，agy 随后撤销。12 条会话的成员和主线保留。两端核对修订、激活编号、实际排列和来源，进程 29026、29070、3454 在这次冻结后的切换期间不变。另一个冻结宿主上以同一激活编号连续两次进入、退出输入条件，两个服务都按条件变更 | 统一提交点在 TakuAgent，Assistant 于下一次目录读取消费决定。未证明既有窗口立即重排、多个代码副本分布式提交或跨屏同帧。电脑安装测试宿主、提交自然语言文本、提供测试输入和采证。设备沿用原版 Broker，专用 AVD 才验证了新目录读取协议 |
| W3 故障隔离 | 隔离 Android 17 强停 Assistant 曾连带终止桌面。改用生命周期独立的 provider 客户端后，两次专用 AVD 实验均观察到 Assistant 退出、会话目录输入不可用、原桌面和 Broker 仍在、新消费者重新采用同一签名版本并可撤销。保留失败记录及最终复测 | 强停本身属于服务重启。本次没有强停真机服务，未涵盖每条在途消息、每个长连接或任意服务崩溃 |
| W3 最终冻结宿主 | 修复后 Pixel 的主聊天 agy 生成一个关联函数，输入冲突发生和解除两轮，五次实际目录读取与来源判断正确。三个 PID 在本轮保持 9603、29070、3454。没有再部署代码。最后单独要求 agy 撤销，读回源码为空且回到原序 | 新宿主通过另一次安装和共享包重载接入，不能并入前一宿主的连续性或盲测。条件及测试输入由验收者给出，未证明主动推断用户活动或无人辅助完成全流程 |
| W2 / W3 正式包动态服务 | 2026-12-14，专用 Pixel 9 上正式 Agent、Assistant 本地开发签名构建。手机主聊天的 agy 在固定宿主内创建两个签名服务，动态发布事件投递函数。选择性过滤时两端计数 2 / 1，撤销分发更新后为 3 / 2，服务 revision 不变。隔离 AVD 上故障投递未留下部分计数，坏版自动回退并被拒绝重发。 | 首次接入需更新两个 APK、重建热包和恢复桌面工作区。JS 事务只覆盖一次事件树中的本地状态。故障注入证据来自隔离模拟器。旧组件一项默认状态未挂载时为空，打开后恢复。 |
| W3 主聊天与运行时 | agy.context 经正式主聊天提交路径改变匹配请求的上下文。ACP session/prompt 确认序列 178、179、180 读回 concise → detailed → concise。runtime.dispatch 的新代码在实际服务间投递时执行，支持独立撤销。 | 决策范围是单轮风格与授权订阅集内的事件投递。未替换 agy 可执行文件、模型、Hermes、调度宿主、签名校验器或恢复主体。由电脑驱动需求输入及取证，未做手机独立盲测、性能或全系统验收。 |
| W3 通用方法替换 · 隔离 Android 17 | 先冻结三个类的产物及自有可调试宿主，独立分层抽题。进程内启动类 Size.getHeight 读回 9 → 12 → 9。来自 services.jar 的 RollingBuffer.getValue 变更使同一加权滤波消费者读回 92 → 约 60 → 92，撤销后仍能读到更新期间写入的 75。另测已进入 History.add 的在栈帧与同类两个方法的独立撤销。 | 仅调试应用进程内。服务类由测试应用加载，未替换 system_server 的实例。现有桌面 agy 生成源码，电脑编译、签名与控制。无发布态授权加载、跨进程一致性、自动故障回退、重启持久性或真机性能证据，不计为 W4 盲测通过。 |
| W4 | 继续依据全量清单追踪必查层 | 恢复主体自身更新、全系统性能、故障演练和独立盲测均未验收 |

本轮为本地研发，未合并、未发布。原始证据见[实验复验索引](../LIVEOS_EXPERIMENTS.md)，尚未通过全系统验收。
