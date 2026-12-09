# HaiPro OS 全系统热重载 v2.0：执行契约（单一事实源）

> 状态：**生效中**。基线 tag `baseline/pre-hot-reload-v2` 指向 `cb3ce802`（origin/main，2026-12-09）。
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

## 3. 四阶段十个微里程碑

指标列里的数值是**目标**。每关的真机实测值填到 §5。M1.2 及以后各关的 DoD 是本契约当前的约束版本，开工前如需调整，先改本文件。

### 阶段 1：安全底座

| 里程碑 | 范围 | DoD（全部满足才算完成） | 目标指标 |
| --- | --- | --- | --- |
| **M1.1** 执行契约 + 安全带 | 本文件；`baseline/pre-hot-reload-v2` tag；TakuAgent 原生层的 A/B 双槽（`HotBundleSlotManager`）、Ed25519 + SHA-256 + `rollback_index` + `min_abi` 验签（`HotBundleVerifier`）、fs-verity 封存、3 s Watchdog + 毒包熔断（`HotBundleWatchdog`）、JS 首帧心跳、root-only 演练 inbox、签名工具 `hot-bundle-publish.py` | ① tag 已推到 origin；② 没有信任密钥时，每次启动都 100% 使用 APK 内置包（零破坏）；③ 单测覆盖：A↔B 切换、验签失败拒收、`rollback_index` 降级拒收、3 s 超时回滚 + 拉黑、30 s 窗口内连崩 2 次熔断、双槽都坏时退回黄金包、断电原子性、并发不丢更新；④ Gradle 与 JS 全量测试全绿；⑤ 独立 QA 复核 | 启动解析开销：fs-verity 已封存时 ≤ 5 ms，未封存时对 10 MB bundle 全量 SHA-256 ≤ 60 ms；Watchdog 判定 = 3000 ms ± 1 帧 |
| **M1.2** 签名发布链路 | `ota/apply` 新增 `jsBundle` 组件，Mac 端 `ota-publish` / `ota-serve` 产出 hot-bundle 清单；trust.json 随 APK 资产或 `/system_ext` 下发；`rollbackFloor` 移到 JS 写不到的位置（broker 托管） | ① Mac 发布 → 手机拉取 → stage → 冷启动 TRIAL → commit 全链路在真机跑通；② 远程推送永远不能降级；③ trust 只从只读位置加载（有测试证明）；④ floor 被篡改后仍会拒收旧包 | 发布到 stage 完成 ≤ 1 个 poll 周期 + 下载时间 |
| **M1.3** 真机毒包演练 + 基线 | 4 类毒包：`withhold-commit`、`crash-early`、篡改字节、降级重放；采集冷启动 Commit/Photon 基线 | ① 4 类毒包在 Pixel 9 上都自动回到 `last_good` 或黄金包，坏 build 进入 `quarantine.list`；② 不出现启动死循环；③ 基线数据（n ≥ 20，p50/p95）入库 | 回滚后首帧（Photon）≤ 3 s + 一次冷 reload |
| **M1.4** 离线自保 + 断点续传 | HTTP Range 续传，下载暂存区原子提交，断网和断电恢复 | ① 下载在任意字节处中断都能续传，完成后验签结果一致；② 断网时启动 100% 使用 `last_good`；③ 故障注入覆盖截断、重复、乱序和断电 | 续传额外开销 ≤ 1 个 RTT |

### 阶段 2：进程内温重载

| 里程碑 | 范围 | DoD | 目标指标 |
| --- | --- | --- | --- |
| **M2.1** 单 Host 原地 reload | 已 commit 的新包不用重启进程，直接调用同一 `TakuReactHost.reload()` 生效；切包前对动画执行 `cancelAnimation` 并清理 `UIRuntime`（红线 3） | ① 全程只有一个 ReactHost（有测试证明）；② 动画中切包不崩溃，也没有残留 worklet；③ reload 后 3 s 内没收到 commit 照样回滚 | 温重载 Commit p50 ≤ 400 ms / p95 ≤ 800 ms；Photon p50 ≤ 500 ms |
| **M2.2** 会话状态保持 | reload 前后保留导航栈、草稿和滚动位置（快照 + 恢复） | ① 正在输入的草稿、当前会话、面板路由在 reload 后保持不变；② 快照损坏时安全丢弃，不阻塞启动 | 恢复开销 ≤ 50 ms |
| **M2.3** HBC 预编译 + 页缓存预热 | 发布时预编译 `.hbc`，stage 后用 `posix_fadvise(WILLNEED)` 或顺序读预热（不用 `mlock`，不用 memfd，红线 4、7） | ① 加载的是 fs-verity 封存过的磁盘文件；② 预热失败不影响正确性 | 冷 reload 中 bundle 加载段 p50 降低 ≥ 30%（对比 M1.3 基线） |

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
- Watchdog 只在有 Activity 真正显示该包时才开始计时（headless JS 启动不会产生首帧，不计入）。
- fs-verity：通过 `FileIntegrityManager.setupFsVerity` / `getFsVerityDigest` 反射调用。公开 SDK 36/37 不包含这两个方法；如果被拒（隐藏 API 策略、文件系统或内核不支持），只打印降级日志，启动时改为全量校验 SHA-256。是否需要 ROM 侧豁免或 JNI ioctl，留到 M1.3 用真机结论决定。
- 已知限制（后续里程碑处理）：`rollbackFloor` 目前存放在 JS 能写到的 app 私有目录（M1.2 迁走）；已 commit 的 build 发生原生崩溃（非 Java/JS 异常）时，不计入早夭计数。

### 4.3 毒包演练（M1.1 提供接口，M1.3 在真机执行）

1. 签名：`python3 flavors/haipro/ota/hot-bundle-publish.py sign --signing-key <密钥> --bundle <bundle> --build-id <id> --rollback-index <n> --drill withhold-commit|crash-early --out-dir <dir>`。`drill` 字段在签名 payload 里，只有持有者密钥能产出。
2. 信任：`hot-bundle-publish.py trust --signing-key <密钥>` 输出 trust.json（只含公钥），再放进只读位置。
3. 投递：`hot-bundle-publish.py drill-commands --out-dir <dir> --serial <serial>` 打印 adb root 命令。包会被放进 root-only 的 `files/hot_inbox/`，第一次冷启动时 stage，第二次冷启动进入 TRIAL。
4. 观察：`adb logcat -s HotBundle`，`active_slot.json`、`quarantine.list`、`hot_inbox/last_result.json`；在 JS 里调用 `TakuAgent.hotBundleStatus()`。
5. 期望：`withhold-commit` 在 3000 ms 时回滚，回滚后同一个 ReactHost 执行 `reload()`，加载 `last_good`，该 build 进入 quarantine；`crash-early` 在 commit 1.5 s 后崩溃，连续两次后熔断。

## 5. 状态追踪表

每关合并后由该关的 PR 更新这张表。真机数据填 p50/p95（n）；还没测的填「—」。

| 里程碑 | 状态 | PR | 合并 SHA | 独立 QA | Commit p50/p95 | Photon p50/p95 | 毒包演练 | 备注 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| M1.1 | 待 QA | [#121](https://github.com/programmerguys/haipro-os/pull/121) | — | 待定 | — | — | 接口就绪，真机待 M1.3 | 本单不刷机，避免与 Gemini Live 推包冲突 |
| M1.2 | 未开始 | — | — | — | — | — | — | |
| M1.3 | 未开始 | — | — | — | — | — | — | |
| M1.4 | 未开始 | — | — | — | — | — | — | |
| M2.1 | 未开始 | — | — | — | — | — | — | |
| M2.2 | 未开始 | — | — | — | — | — | — | |
| M2.3 | 未开始 | — | — | — | — | — | — | |
| M3.1 | 未开始 | — | — | — | — | — | — | |
| M3.2 | 未开始 | — | — | — | — | — | — | |
| M4.1 | 未开始 | — | — | — | — | — | — | |
