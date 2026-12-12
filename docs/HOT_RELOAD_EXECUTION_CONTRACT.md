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
| G3 | **先装安全带** | 任何会改变 JS 或原生加载路径的改动，都要在 M1.1 的 A/B 槽 + 1.5 s Watchdog + 毒包熔断已经合入**之后**再做。安全带默认对新功能生效，不留绕过开关（`hot_slots/disabled` 这类运维熔断开关除外，它只能退回 APK 内置包）。 | 依赖 M1.1 已合入；新路径经过 `HotBundleSlotManager` |
| G4 | **真机双口径 Benchmark + 毒包演练** | 性能结论只认 Pixel 9 真机数据。同时报 **Commit 口径**和 **Photon 口径**（定义见 §4.1），给出 p50/p95，样本数 ≥ 20。涉及加载路径的里程碑必须做毒包演练（§4.3），全部自动回滚才算过。模拟器和 JVM 测试只能说明逻辑正确，不能当性能证据。 | PR 附原始数据文件与采集命令；有毒包演练日志 |
| G5 | **离线自保 + 断点续传** | 没有网络、下载中断、断电或进程被杀的时候，设备要始终能用 `last_good` 或 APK 内置包启动。任何下载都必须能断点续传，只认已验签的完整包。 | 故障注入测试覆盖断网、截断和断电；真机拔网演练 |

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
| **M1.1** 执行契约 + 安全带 | 本文件；`baseline/pre-hot-reload-v2` tag；TakuAgent 原生层的 A/B 双槽（`HotBundleSlotManager`）、Ed25519 + SHA-256 + `rollback_index` + `min_abi` 验签（`HotBundleVerifier`）、fs-verity 封存、1.5 s Watchdog + 毒包熔断（`HotBundleWatchdog`）、JS 首帧心跳、root-only 演练 inbox、签名工具 `hot-bundle-publish.py` | ① tag 已推到 origin；② 没有信任密钥时，每次启动都 100% 使用 APK 内置包（零破坏）；③ 单测覆盖：A↔B 切换、验签失败拒收、`rollback_index` 降级拒收、1.5 s 超时回滚 + 拉黑、30 s 窗口内连崩 2 次熔断、双槽都坏时退回黄金包、断电原子性、并发不丢更新；④ Gradle 与 JS 全量测试全绿；⑤ 独立 QA 复核 | 启动解析开销：fs-verity 已封存时 ≤ 5 ms，未封存时对 10 MB bundle 全量 SHA-256 ≤ 60 ms；Watchdog 判定 = 3000 ms ± 1 帧 |
| **M1.2** 开发态无线 HMR 极速化 | Debug 包前台持有 `WIFI_MODE_FULL_LOW_LATENCY` WifiLock（`DevWifiLowLatencyController`，`WAKE_LOCK` 只在 debug manifest 声明）；开发态默认启用 Expo 58 内置 `Noxcturnal` 原生 Oxc 工作器（`scripts/metro-transform-mode.cjs` + `app.config.js`，保留原 SWC 自定义 `babelTransformerPath` 为 `HAIPRO_FAST_TRANSFORM=swc` 显式回退，生产 100% 原版 Babel）；Metro HMR 自适应防抖（`scripts/metro-hmr-debounce.cjs`：单文件保存 0 ms 立即刷出，突发多文件变更 8 ms 合批）；开发态 `update-done` 立即刷新（`src/native/hmrFastRefresh.ts`，消除 `require.js` 30 ms 等待）；App 内 HMR 测速探针（`src/native/hmrProbe.ts`） | ① Release 包零持锁、零 WifiManager 调用，Debug 包锁随前台 Activity acquire/release，缺权限或 `WifiManager == null` 时降级不崩溃（Kotlin 单测）；② 仅开发态启用快轨（默认 Expo 58 `Noxcturnal`，显式 `HAIPRO_FAST_TRANSFORM=swc` 切回 SWC），生产/CI 100% 走原版 Babel，`HAIPRO_FAST_TRANSFORM=0` / `HAIPRO_NOXCTURNAL=0` 一键纯 Babel；显式要求快轨却缺依赖时启动即报错；③ 经 Expo transform worker 全流程，依赖集合与 React Refresh 注册一致；④ 自适应防抖只改 Metro 真实存在的调用点，并做版本与源码形态校验，不写无效配置字段；⑤ 本地单文件转译微基准与 Mac 端写盘→HMR update 测速入库（§4.4）；⑥ 真机按 §4.4 采集 HMR Commit/Frame（n ≥ 20，p50/p95），开/关低延迟锁各一组；⑦ 独立 QA 复核 | 单文件转译（典型业务 `.tsx`）≥ 3×；Mac 写盘→HMR update p50 ≤ 50 ms（典型业务文件）；真机开锁后 HMR Frame 的 p95−p50 抖动比关锁时下降 |
| **M1.3** L2 生产态单 VM 拆包热更 | 2 层静态拆包（`scripts/split-bundle.cjs` + `scripts/build-split-hbc.cjs`：同一 Metro 图序列化两次，`vendor.hbc` = prelude/polyfills/`node_modules`，`app.hbc` = 一方模块 + `__r`；模块 ID = 位置无关路径键的 FNV-1a，按层分段）；HPD1 差分（`flavors/haipro/ota/hpdiff.py` / `HotBundleDelta.kt`）+ `hermesc -base-bytecode` 双编译择小；签名清单 v2 `haipro.hot-bundle/2`（`hot-bundle-publish.py sign-split` / `verify-split`）；端侧 `HotBundlePrewarmer`（还原 → SHA-256 + Ed25519 → fs-verity → 页缓存预热）、`HotBundleSplitLoader`、`HotCutCoordinator` + `HotCutAnimationBarrier` + `SurfaceLazyInvalidationRegistry` + `HotCutStateSnapshot`；JS `src/native/hotCut.ts` | ① 未设 `HAIPRO_SPLIT_LAYER` 时 APK 包的序列化方式（Metro 顺序模块 ID、Expo serializer）不变，没有信任密钥时端侧零行为变化（不装 loader、不建快照文件、JS 不改 `Animated`）；② 两层链接检查通过（每个模块 ID 唯一且落在本层分段，每个依赖和 `__r` 目标恰好由一层定义），相同 JS 编译出相同 `.hbc`；③ 补丁与每层文件的 SHA-256 都在签名 payload 里，补丁绑定 base 与结果摘要；损坏补丁、摘要不符、缺 base、布局混用一律拒收且不留残留；未变的 vendor 以 `reuse` 硬链接（保持 fs-verity 封印）；④ 还原、验签、封存、预热全部在后台完成，热切只从 COMMITTED + pending 起跳，经动画屏障（无动画静跳 / 有动画 `stop`·`cancelAnimation` 后等 2 帧 / 有手势或无应答推迟）后走 M1.1 的 `resolveForLaunch` → TRIAL → 1.5 s Watchdog，同一 ReactHost `reload()`；⑤ 离屏 Surface 只打脏标记，唤醒时按需重建；⑥ 状态快照按键细粒度读写，单值 ≤ 16 KB，超限拒收，崩溃撕裂的尾记录丢弃；⑦ Kotlin / JS / Python 单测与本地差分基准入库（§4.5）；⑧ 真机按 §4.1 采集热切 Commit/Photon（n ≥ 20，p50/p95）、拆包加载顺序与预热收益；⑨ 独立 QA 复核 | 单行改动补丁 ≤ 16 KB；无动画热切 Commit p50 ≤ 400 ms、Photon p50 ≤ 500 ms（同 M2.1）；屏障静跳 ≤ 2 ms、强清 ≤ 2 帧；快照恢复 ≤ 2 ms |
| **M1.4** 真机毒包演练 + 基线 | 4 类毒包：`withhold-commit`、`crash-early`、篡改字节、降级重放；采集冷启动 Commit/Photon 基线 | ① 4 类毒包在 Pixel 9 上都自动回到 `last_good` 或黄金包，坏 build 进入 `quarantine.list`；② 不出现启动死循环；③ 基线数据（n ≥ 20，p50/p95）入库 | 回滚后首帧（Photon）≤ 3 s + 一次冷 reload |
| **M1.5** 离线自保 + 断点续传 | HTTP Range 续传，下载暂存区原子提交，断网和断电恢复 | ① 下载在任意字节处中断都能续传，完成后验签结果一致；② 断网时启动 100% 使用 `last_good`；③ 故障注入覆盖截断、重复、乱序和断电 | 续传额外开销 ≤ 1 个 RTT |
| **M1.6** 签名发布链路 | `ota/apply` 新增 `jsBundle` 组件，Mac 端 `ota-publish` / `ota-serve` 产出 hot-bundle 清单；trust.json 随 APK 资产或 `/system_ext` 下发；`rollbackFloor` 移到 JS 写不到的位置（broker 托管） | ① Mac 发布 → 手机拉取 → stage → 冷启动 TRIAL → commit 全链路在真机跑通；② 远程推送永远不能降级；③ trust 只从只读位置加载（有测试证明）；④ floor 被篡改后仍会拒收旧包 | 发布到 stage 完成 ≤ 1 个 poll 周期 + 下载时间 |

### 阶段 2：进程内温重载

| 里程碑 | 范围 | DoD | 目标指标 |
| --- | --- | --- | --- |
| **M2.1** 单 Host 原地 reload | 已 commit 的新包不用重启进程，直接调用同一 `TakuReactHost.reload()` 生效；切包前对动画执行 `cancelAnimation` 并清理 `UIRuntime`（红线 3） | ① 全程只有一个 ReactHost（有测试证明）；② 动画中切包不崩溃，也没有残留 worklet；③ reload 后 1.5 s 内没收到 commit 照样回滚 | 温重载 Commit p50 ≤ 400 ms / p95 ≤ 800 ms；Photon p50 ≤ 500 ms |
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
 COMMITTED ─────────────────────────► pending ─────────► TRIAL ──commitReady()≤1500ms──► COMMITTED (floor↑)
     ▲                                                     │
     │        超时 / TRIAL 内崩溃 / 上次 TRIAL 已上屏未 commit 就死亡
     └──────── 回滚：last_good → 另一个曾 commit 的槽 → APK 黄金包，坏 build_id 写入 quarantine.list
 已 COMMITTED 的 build：30 s 早夭窗口内连续崩 2 次 → 同样回滚并拉黑
```

- 目录：`/data/user/0/org.agentos.agent/files/hot_slots/{slot_a,slot_b}/{index.android.bundle,manifest.json}`、`active_slot.json`（temp + fsync + rename + 目录 fsync）、`quarantine.list`、`disabled`（运维熔断）、`.lock`（跨进程锁）。
- 信任锚只从只读位置加载：APK 资产 `hot-bundle/trust.json`，或 `/system_ext/etc/haipro/hot-bundle-trust.json`、`/product/etc/haipro/hot-bundle-trust.json`。没有信任锚时功能完全不生效，连目录都不会创建。
- **仅限启用了离线基线的开发构建**。APK 的同一个只读 `hot-bundle/trust.json` 可显式固定系统 Assistant 的现行签名证书 DER 摘要、唯一 authority 和同 APK 基线 ID，委托它提供本机 Ed25519 签发公钥。此路径还须校验 Android 平台签名、固定包名、系统 UID、签名权限、主用户前台与解锁状态、APK 内基线和单一返回公钥。委托缺失、超时或任一不符时不接受设备公钥。调用者、收件箱、应用可写目录或网络不能设置锚。设备私钥只在 Broker 私有目录生成和使用。普通构建的静态锚和禁用规则不变。
- 首次准备只处理受信安装包内的通用资产。基线必须经过已有签名验证、槽位准入、TRIAL、首帧提交和隔离机制，不得从测试入口写活动槽。保留健康槽、救援开关、用户源码、任务和历史。设备端 `liveui/bootstrap` 的 ready 还要求真实宿主对同一版本、提交和自动切换就绪的回读。它只表示源码更新环境可用，不证明模型能接题或用户界面已生效。
- Watchdog 只在承载 React 的 Activity（`ReactActivity` / `DefaultHardwareBackBtnHandler`，或实现 `HotBundleReactHostActivity` 标记）真正显示该包时才开始计时；纯原生页面（如 `ServiceSetupActivity`、`MenuReviewActivity`）和 headless JS 不产生 JS 首帧，不计入。最后一个 React Activity 暂停/停止/销毁时取消计时，回到前台重新给满 1500 ms。arm / disarm / commit 走独立的轻量线程，不排在收件箱拷贝或热切后面，过期代际（`launchAt`）的 arm 直接丢弃。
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
5. 期望：`withhold-commit` 在 1500 ms 时回滚，回滚后同一个 ReactHost 执行 `reload()`，加载 `last_good`，该 build 进入 quarantine；`crash-early` 在 commit 1.5 s 后崩溃，连续两次后熔断。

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
3. **可靠性只靠自愈。** 1.5 秒看门狗自动回滚、黄金保底壳、`evolve/` 一键撤销。
4. **只保留回滚成立的两个物理条件，它们不是权限：** 结构校验（解析失败的表不生效，旧表继续用）；自愈内核（`PolicyHost` 与内置表、`HotBundleSlotManager` / `HotBundleWatchdog` 与 APK 内置包、`guard.sh` 与黄金副本、OTA 看门狗、账本 `refs/clean`、原生救援磁贴）不在任何热车道的寻址范围里，改它走 APK / ROM 慢车道。

已接受的后果写一次，不做成闸门：网页或消息里的提示注入可以经 Agent 直达输入焦点策略和系统界面代码；回滚能撤销「改坏了」，撤销不了已经发出去的东西。四个写入口都是单点（`LivePolicyBus.put`、`OnDeviceHotPatchService.apply`、`guard.sh cut`、`EvolveLedger.commit`），以后要加闸只改这四处。

**和本契约的关系：**

- 五道闸门照旧适用：G2 作者不自合、独立 QA 逐条复核；G4 性能结论只认 Pixel 9、n ≥ 20、报 p50/p95；凡涉及加载路径都做毒包演练。拍板去掉的是权限闸，不是这五道质量闸。
- 七条红线不动。说明一条：B3 的常驻微链接器（Broker 里的 `MicroLinker`）不是红线 5 说的 `hermesc-daemon`。它只把已编好的模块源码按链接表重写成 `__d(...)` 定义，不编译 Hermes 字节码；手机上本来就没有 `hermesc`。
- 接缝（PR A0）：`haipro` op 的 `policy/*`、`shell/*`、`state/*`、`hotpatch/*`、`evolve/*` 五个动作族经 `LiveOsFamilies` 按类名加载；TakuAgent 侧经 `LiveOsHost` 与 JS 的 `liveOsCall`；主机侧 `haipro live TOOL`；`haipro ship --hot` 的 `shell_warm_cut` 通道（没有壳构建后端时与今天一样以退出码 3 拦截）。之后的 Live-OS PR 只新增文件，不再改本契约以外的共享热文件。
- 状态不写进 §5 的大表：每张 Live-OS PR 写自己的 [`docs/live-os/status/<PR>.md`](live-os/status/README.md)。

## 7. Fusion 扩展

手机版 Fusion Mode（刘海任务三态、侧键就地问答、就地写回、选中文字与分享、负一屏四标签、轮盘与 Mac Agent 军团）沿用本契约的流水线与五道质量闸门，自己的契约、接缝、Token 与每张 PR 的状态都在 [`docs/fusion/`](fusion/README.md)。接缝（FM-0）在 Live-OS 接缝上再挂一层：`haipro` op 的第六个动作族 `fusion/*`（`FusionActions` 按名字加载各组）、`LiveOsHost` 的 `FusionInstaller`、Home 的 `FusionHost` / `FusionSeams`、十个 `fusion.*` 策略口与两格状态，主机侧 `haipro fusion TOOL`；之后的 Fusion PR 只新增文件或只改归自己独占的文件。


## 8. 下一代 LiveOS 的实施与验收

### 8.1 唯一交付目标

基线为 #196，应用层开发集成基线为 `4b0f1578`。沿用 G1–G5 和第 2 节全部约束。[八项方案](live-os/next-generation.md)及其[开发记录](live-os/status/next-integration.md)用于追溯已有机制与对照实验。N1–N8 不能单独构成终局验收。#180 已将前台 TRIAL 的提交时限改为 1500 ms，保留 30 s 早夭观察，增加 10 s 两次故障锁定内置包。早期设备记录保留原实验时限。

用户在日常操作中用自然语言提出需求。手机 Agent 在当前授权内识别缺口，自己编写、测试、加载并验证此前没有的新行为。用户继续使用手机，随时追问、改写一部分或撤销它，已完成的工作保留。允许使用已授权的模型推理。开发机只负责准备通用宿主和采证，不能在接题后替手机写代码、编译、修补宿主、投递答案或代做业务操作。

### 8.2 防止偏离与盲测判定

1. **先冻结再出题**。记录 ROM、APK、Broker、运行时、签名拆包、工具包和预置扩展的版本或摘要，标出缺项。由独立 QA 在冻结之后提出未见过的真实需求，分别封存首问、后续改变条件的追问、通过与失败判据。保留可追溯的出题顺序和冻结指纹。公开练习、未交付到手机、只读预检均不得记作通过。
2. **由手机完成**。QA 以日常入口逐步提交，不透露追问或答案。要求能定位到构建后产生的新逻辑、执行过的版本和真实数据源。退出预览，从原系统入口操作并核实真实后果，GUI 与 Agent 同源。靠预置模板、固定动作、专用面板或演示数据即可过的题作废重出。任何为某题重建的宿主都只能参加新的未知题。
3. **连续修改和故障恢复**。每题在运行中追加修改。核对输入、手势、音频、后台业务、状态与身份，修改前后任务不能重发。只撤销本次能力并恢复，保留已发生的业务事实。验证进程和整机重启、错误版本自动恢复、断网及中断。需要声振的项目在用户休息期间留待后测，不以跳过计通过。
4. **连续三轮**。每轮至少两个不同领域的新需求，三轮合计覆盖界面创造、交互改写、系统行为、跨能力组合、后台逻辑、Agent 自身扩展。每题均满足上述条件，一轮才通过。失败保留反例，修复后用新题重新累计。正式结论需独立审查证据和复现步骤。
5. **性能**。遵循第 4 节及 [W1–W5](live-os/next-generation.md#72-计时与性能预算)。同一设备、操作、效果、持久性和计时端点，记录提交、目标像素实际呈现、首次交互成功及是否发生全局重载。高频修改端到端 100 倍为挑战目标，简单局部修改争取一帧。另列生成耗时及完整用户等待时间。禁止将局部提交和完整源码更新相除，保留失败、回滚和离群样本。

### 8.3 执行与证据

能力写入按用户域、请求 ID、命令摘要和预期根去重。收到候选、有效版本、目标画面与操作成功分别回读。普通主题与场景共享权威数据，不允许失败后残留半条场景。撤销定义不能重做历史外部动作。保护回滚、救援和签名校验，禁止为演示绕过加载约束。

每轮用[方向说明](../LIVEOS_VISION.md)复核通用价值，更新[进度索引](../LIVEOS_PROGRESS.md)和[实验记录](../LIVEOS_EXPERIMENTS.md)。沿用第 6 节约定，合并与 G2 状态只在对应 PR 的状态页登记，目标和口径以本节为准。三轮正式盲测当前 **0/3**，尚未发起。
