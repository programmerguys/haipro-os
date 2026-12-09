# hotcut：broker-mux + haipro-supervisor 零断连热切底座

热重载 v2.0 微里程碑 M2.2（守护进程热切底座）的 Go 实现，规则见 [执行契约](../../../docs/HOT_RELOAD_EXECUTION_CONTRACT.md)。本目录是独立 Go module（Go 1.22+，唯一外部依赖 `github.com/coder/websocket`，与 [`connect/`](../connect/README.md) 同版本），不参与仓库根目录构建。

同一 PR 的另外两块：

- Broker（Java）：[`RuleBundleRegistry`](../../../system/assistant/broker/org/agentos/lab/RuleBundleRegistry.java)（`bundles/` 规则包 RCU 热载）、[`InvokeBus`](../../../system/assistant/broker/org/agentos/lab/InvokeBus.java)（版本化 `invoke(capability, payload)`）、[`RollbackIndexStore`](../../../system/assistant/broker/org/agentos/lab/RollbackIndexStore.java)（broker 托管的防降级 floor）。
- haipro-connect：双隧道 `tunnel_epoch` Make-Before-Break 切换，见 [`docs/haipro-connect.md`](../../../docs/haipro-connect.md)。

## 结构

```text
 外部客户端 (WS / SSE / HTTP)                    haipro-supervisor
        │  长连接只在这里终结，永不迁移            │  验签 → 拉起 → 1 字节就绪 → 切流 → 3 s 看门狗
        ▼                                         ▼ admin (UDS, JSON lines)
 ┌──────────────── broker-mux（极薄、常驻、不含业务逻辑）────────────────┐
 │ 连接表 · 暂存队列 · 切流屏障 · 未确认帧重放                              │
 └───────┬──────────────────────────────────────────────┬──────────────┘
         │ memfd 环 ×2（SCM_RIGHTS 交接）+ 控制连接上的 1 字节唤醒│
         ▼                                              ▼
   worker 槽 A（Active，可写）                      worker 槽 B（Warm Standby，只读预热）
   /data/haipro/slots/a                            /data/haipro/slots/b
```

| 包 / 二进制 | 作用 |
| --- | --- |
| [`ring`](ring/ring.go) | 单生产者单消费者无锁帧环：一个 mmap 描述符（Linux/Android 用 `memfd_create`，其他系统用立即 unlink 的临时文件），`sync/atomic` 游标，`madvise(MADV_WILLNEED)` 预热 |
| [`wire`](wire/wire.go) | 32 字节帧头、双向通道（两个环 + 控制连接上的 1 字节唤醒，proto 2 起不再在途传 socket）、控制 socket（JSON 行 + `SCM_RIGHTS`） |
| [`mux`](mux/mux.go) / `cmd/broker-mux` | 终结外部连接、维护连接表、切流屏障、worker 死亡时暂存并重放 |
| [`worker`](worker/worker.go) | worker SDK：Warm Standby、`WriteGate`（拿到 Active 令牌前拒绝一切写事务）、Quiesce、1 字节就绪信号、`WarmFile` |
| [`supervisor`](supervisor/supervisor.go) / `cmd/haipro-supervisor` | A/B 槽：Ed25519 验签、SHA-256、rollback floor、隔离名单、3 s 看门狗 + 试用期回滚、崩溃重启 |
| `cmd/hotcut-echo-worker` | 参考 worker（故障注入：`HOTCUT_FAULT=exit-before-ready,no-probe,exit-after-activate,...`） |
| `cmd/hotcut-bench` | 本机 Cutover 微基准 |

## 切流屏障

```text
pause dispatch → 等待正在写入旧环的 Send 结束
→ TQuiesce（环内帧，排在所有数据帧之后）→ 旧 worker 处理完、提交、关闭写闸 → TQuiesced
→ TActivate(token) → 新 worker 打开写闸 → TActive
→ 原子切换 active 指针 → 向新 worker 重新宣告存活连接 → 按序冲刷暂存队列 → resume
→ TProbe(token) → TProbeOK（健康）
```

屏障帧和数据帧走同一个环，“屏障之前的帧都已完成”不需要额外记账（Chandy–Lamport marker 的同构做法）。旧 worker 没有在超时内 Quiesce 时，切流放弃，旧 worker 继续 Active，绝不出现两个写者。新 worker 拒绝激活时，旧 worker 重新激活。

有界与隔离（红队 C 加固）：

- 每个阶段（等待在途 dispatch、推 `TQuiesce` 并等 `TQuiesced`、推 `TActivate` 并等 `TActive`）都受 `BarrierTimeout` 约束：屏障帧用 `Duplex.SendContext` 推送，worker 停止消费、环满时到时即放弃，绝不无限自旋。
- 往环里推帧时从不持有 `m.mu`：重新宣告的 `TOpen` 先排到队首，再由 `flushTo` 在锁外按序推送；目标 worker 卡住时剩余帧留在队列（dispatch 保持暂停、保序），后台 `kick` 继续重试，mux 的状态查询、dispatch 与死亡处理不受影响。
- `TActivate` 超时：立即关闭目标的通道将其隔离；worker 在打开写闸前会先探测通道是否已被关闭，迟到的激活永远不会形成第二个写者。旧 worker 一旦 `TQuiesced` 就不再是 active；只有重新激活成功（并用新 token 重新探活）才恢复，否则同样隔离、流量排队，绝不灌给写闸已关的 worker。
- worker 的 `OnQuiesce` 返回错误时不回 `TQuiesced`、重新打开写闸：mux 超时放弃切流，旧 worker 仍是唯一写者。
- proto 2：唤醒字节直接走控制连接，SCM_RIGHTS 只传两个环 fd。不再在途传 socket：proto 1 下，另一个进程大量关闭 Unix socket 时，新 attach 的 worker 会在对端仍打开（fd、inode 均未变）的唤醒 socket 上读到 EOF（macOS 上加压可稳定复现，main 上同样存在）；现象与内核在途描述符 GC 冲掉传输中 socket 的竞态一致（推断，未做内核跟踪）。

保证：计划内切流是 exactly-once 且保序。worker 崩溃时，未确认（`TAck`）的帧回到队首，重放给下一个 Active worker，是 at-least-once。客户端连接在任何情况下都不会断开；只有不读数据的慢客户端，或暂存队列满（`MUX_QUEUE_FULL`，WS 1013）时才会被断开。

## Warm Standby 与 SQLite

worker 在 Standby 阶段只能做只读工作：SQLite 用 `mode=ro` + `PRAGMA query_only=1` 打开，数据库须为 WAL 模式，热文件用 `WarmFile` 预热（只读 mmap + `MADV_WILLNEED`）。`WriteGate.Begin()` 在收到 `TActivate` 之前一律返回 `WORKER_STANDBY_READ_ONLY`。所以 Standby 永远不会拿 RESERVED 锁，Active worker 也就不会因为它遇到 `SQLITE_BUSY`。Quiesce 会等待所有已打开的写事务提交完再关闭写闸。[`tests/test_warm_standby_sqlite.py`](tests/test_warm_standby_sqlite.py) 用真实 SQLite 证明这套规则依赖的三件事：只读预热不触发 BUSY；激活前写入会触发 BUSY（这正是写闸要防的）；Quiesce 之后的交接无需等待。

## 槽与 supervisor

- 槽文件：`<slots>/<a|b>/manifest.json`（`haipro.slot/1`：`buildId`、`rollbackIndex`、`keyId`、`payload{path,sha256}`、`args`），`manifest.sig` 是对 manifest 原始字节的 base64 Ed25519 签名。信任文件 `haipro.slot-trust/1` 只从只读位置读取（默认 `/system_ext/etc/haipro/slot-trust.json`）；没有信任文件，supervisor 拒绝启动。
- 部署：验签 → 拉起，通知管道作为 fd 3（`HOTCUT_NOTIFY_FD`），与 s6 notification-fd / `sd_notify` 同构 → 在 3 s 内收到 1 字节 `R` → `mux.Cutover` → 试用期 3 s：必须答复探针，且在窗口结束时仍存活 → 提交（`supervisor.json` 原子替换，floor 上调，停掉旧 worker）。
- 回滚：试用期内探针超时或进程死亡 → 切回仍在 Warm Standby 的旧 worker，停掉新 worker，build 进入隔离名单。拉起阶段失败根本不会碰到流量。验签类拒收（签名、摘要、floor、隔离）不进隔离名单。
- 已提交的 Active worker 崩溃：`Watch` 重启它，期间客户端帧由 mux 暂存。
- 非阻塞部署：`DeployAsync(slot)`（admin `{"op":"deploy","slot":"b","async":true}`，CLI `deploy -async`）在切流生效后立即返回 `Report.Phase="probation"`，健康检查、3 s 试用期与提交/回滚在后台完成，期间仍持有 `opMu`（任何操作都不会与它重叠）；`Deployment.Wait()` / `LastDeployment()` / admin `deploy-status` 查询裁决（`committed` / `rolledBack` / `failed`）。切流前的失败（验签、拉起、切流）同步返回 `failed`。已有操作在进行时 `DeployAsync` 不排队，直接返回 `SUPERVISOR_BUSY`；同步 `Deploy` 行为不变。`Shutdown` 会等后台裁决结束后才返回。
- `Boot` / `Deploy` / `Watch` 的重启由 `opMu` 串行化；每个进程从 spawn 起就被登记（未提交的在 staging），`Shutdown` 会杀掉全部在途与活跃 worker，并且总是对整个进程组发信号（`kill(-pgid)`），worker fork 出的子进程不会残留；试用期中的部署看到 Shutdown 会立即放弃，不回滚、不隔离 build。

```bash
haipro-supervisor keygen -out signing-key.json > slot-trust.json   # 私钥不入仓
haipro-supervisor sign -key signing-key.json -slot-dir /data/haipro/slots/b -build b-42 -rollback-index 42 -payload worker
broker-mux -listen 127.0.0.1:8790 -control /data/haipro/run/broker-mux.sock
haipro-supervisor run -trust /system_ext/etc/haipro/slot-trust.json
haipro-supervisor deploy -slot b
haipro-supervisor deploy -slot b -async && haipro-supervisor deploy-status
```

## 红线自查

- 不用 eBPF `SK_LOOKUP` / `SO_REUSEPORT`：外部 socket 只有一个普通 listener，连接从不迁移，迁移的只是帧。
- 不用 `io_uring`，不用 `mlock`：只用普通 `read`/`write`/`sendmsg`，预热用零特权的 `madvise(MADV_WILLNEED)`。
- `memfd` 只用于 IPC 环，不用于加载 `.hbc`（红线 4 针对的是 bundle 加载路径）。

## 测试与基准

```bash
cd flavors/haipro/hotcut
go test -race ./...                                   # ring / mux / worker / supervisor
python3 -B -m unittest discover -s tests -p 'test_*.py'
go run ./cmd/hotcut-bench -cutovers 200 -clients 8 [-quiesce-fsync] -out bench.json
```

2026-12-09 本机实测（Mac，darwin/arm64，14 核；回环 + 两个真实 worker 进程。原始数据：[无提交](../../../evidence/builds/2026-12-09-m2-2-hotcut-mac-cutover.json)、[Quiesce 带 fsync](../../../evidence/builds/2026-12-09-m2-2-hotcut-mac-cutover-fsync.json)）：

| 场景 | Cutover 窗口 p50 / p95 / max | 切流期间 RTT p95 | 消息数 | 丢失 / 乱序 / 断连 |
| --- | --- | --- | --- | --- |
| 200 次 A↔B，8 个 WS 客户端各 1 kHz，Quiesce 无提交 | 0.050 / 0.075 / 0.117 ms | 0.110 ms（稳态 0.108） | 26 534 | 0 / 0 / 0 |
| 同上，Quiesce 时提交 64 KiB 并 fsync | 4.69 / 5.26 / 8.75 ms | 4.55 ms（稳态 0.113） | 34 034 | 0 / 0 / 0 |

worker 从拉起到就绪约 5–9 ms。按契约闸门 G4，这些是逻辑层证据，不是性能结论：真机 30–50 ms 目标要用同一个基准在 Pixel 9 上复测。

## 已知限制（后续）

- Java broker 还没有作为槽 worker 接入。现在 broker 进程本身仍由 init 直接拉起；本目录交付的是底座、协议和参考 worker。Java 端读写环需要 `MappedByteBuffer` + `VarHandle` 的 acquire/release 实现（ART API 33+ 支持），布局见 [`ring/ring.go`](ring/ring.go) 文件头。
- init rc / SELinux 接线（`broker-mux`、`haipro-supervisor` 服务定义，`/data/haipro` 标签）以及真机演练，留给真机里程碑。
