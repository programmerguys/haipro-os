# HaiPro OS 定制层（`flavors/haipro/`）

## 定位

HaiPro OS 是基于开源 [Taku OS](https://github.com/Taku-OS/taku-os) 构建的个人 AI 手机发行版与 Fork 样板，保留 Taku OS 核心系统架构、包名与安全隔离，仅通过独立 `flavors/haipro/` 定制层实现品牌个性化、独立 OTA 频道与预装个人助理工作流技能，方便长期无痛同步上游更新。

设计原则：

- **只增不改**：定制内容集中在 `flavors/haipro/`，Phase 1 对上游文件的唯一改动是在 [`AgentSkills.java`](../../system/assistant/broker/org/agentos/lab/AgentSkills.java) 的内置列表末尾追加一项（以及对应测试）；Phase 2–4 的接线点见文末对应小节。上游以后再加内置技能时，这一行可能出现一次很小的合并冲突，保留双方条目即可。
- **核心身份不动**：Android 包名（如 `org.agentos.assistant`、`org.lineageos.updater`）、Provider authority（如 `org.agentos.assistant.permissions`）、上游产品名 `TakuOS` 及其 SHA-256 锁定的品牌/OTA 契约全部保持上游原样，`apply-flavor.py --check` 会主动校验。
- **私钥与托管地址不入仓**：仓库里只有公开的模板和默认值。

## 目录结构

| 路径 | 作用 |
| --- | --- |
| [`flavor.json`](flavor.json) | 发行版配置：名称、上游地址、品牌显示名与版本前缀、OTA 频道与 `otaBaseUrl`、附加内置技能名单 |
| [`apply-flavor.py`](apply-flavor.py) | 幂等的应用 / 校验脚本（`--check` 只读） |
| [`ota-manifest.template.json`](ota-manifest.template.json) | 由 `flavor.json` 生成并提交的 HaiPro OTA 频道模板，`--check` 校验其未漂移 |
| [`sync-upstream.sh`](sync-upstream.sh) | 一键同步上游 `Taku-OS/taku-os` 并运行校验 |
| [`tests/test_apply_flavor.py`](tests/test_apply_flavor.py) | 主机端单元测试（`--check`、幂等性、核心包名保护、OTA 模板渲染、敏感信息扫描） |
| [`bridge/`](bridge/README.md) | Phase 2：Mac / Linux 远端节点参考桥接服务（纯标准库，HMAC 验签、任务白名单、异步回执） |
| [`tests/test_node_bridge.py`](tests/test_node_bridge.py) | 桥接服务单元与 HTTP 端到端测试（含与手机端共享的 HMAC 向量） |
| [`tests/test_node_bridge_events.py`](tests/test_node_bridge_events.py) | Phase 4：持久游标事件队列、签名拉取/写入、受控任务模板执行器测试 |
| [`tests/test_node_bridge_sessions.py`](tests/test_node_bridge_sessions.py) | 跨端会话查阅与调度：`sessions.list` / `sessions.read` / `sessions.send` / `sessions.stop`（真子进程 mock 会话 CLI、来源文件规则、写命令双重开启、消息只走标准输入、参数防注入、超时与退出码、64 KiB 应答上限、签名绑定请求） |
| [`tests/test_node_bridge_screen.py`](tests/test_node_bridge_screen.py) | 统一屏幕工作台的 Mac 驱动：`screen.*`（模拟后端与 CoreGraphics 替身、无 shell 绝对 argv、权限拒绝、坐标换算、截图 64 KiB 预算、UI 树清洗、签名绑定请求） |
| [`miniapps/focus-timer.html`](miniapps/focus-timer.html) | Phase 3：内置示例小工具（黑白极简专注计时器，用 `haipro.storage` 持久化记录） |
| [`brief/`](brief/README.md) | Phase 3：晨间简报的可配置定义 `daily-brief.json` 与校验/渲染脚本 `brief.py` |
| [`tests/test_daily_brief.py`](tests/test_daily_brief.py) | 晨间简报定义校验与绑定渲染测试 |
| [`../../docs/haipro-ambient.md`](../../docs/haipro-ambient.md) | 感知层：标准事件、降噪规则、投递到 single chat、Mac `ambient.event` |
| [`ota/`](ota/README.md) | 双向无感热更：`ota-publish.py`（签名清单）、`ota-serve.py`（只读分发）、`ota-push.py`（远程推送 `ota.apply` 并等回报）；手机端 `OtaUpdateManager`（`ota/config|check|apply|status`，15 秒看门狗自动回滚） |
| [`tests/test_ota.py`](tests/test_ota.py) | 热更发布/签名/验签、篡改与 SHA-256 拒绝、只读分发、推送与回报测试（与 `HaiproOtaTest.java` 共享 HMAC 向量） |
| [`apps/`](apps/README.md) | HaiPro Suite：日报、记忆、白板、指挥台、工具库五款独立桌面 APK（共享设计系统与家族图标，经开放访问 provider 直连 Broker），`build-suite.sh` 一键编译签名 |
| [`tests/test_suite_apps.py`](tests/test_suite_apps.py) | HaiPro Suite 的 Manifest、包名、家族图标、Broker 方法名、小工具 shim 一致性与构建脚本测试 |
| [`../../system/assistant/assets/skills/haipro-personal-workflow/SKILL.md`](../../system/assistant/assets/skills/haipro-personal-workflow/SKILL.md) | 预装的个人助理工作流技能 |

## 运行 `apply-flavor.py`

```bash
# 生成/更新：重新生成 ota-manifest.template.json，并把渲染结果写到 git 忽略的 out/flavors/haipro/
python3 flavors/haipro/apply-flavor.py

# 用自己的 OTA 托管地址渲染 manifest（只影响输出，不改提交的模板）
python3 flavors/haipro/apply-flavor.py --ota-url https://updates.example.org/haipro

# 只读校验：配置完整性、模板漂移、核心包名/authority 未被改动、技能已注册、零敏感信息
python3 flavors/haipro/apply-flavor.py --check

# 单元测试
python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'
```

输出说明：

- `out/flavors/haipro/branding.json`：HaiPro 用户可见品牌（`HaiPro OS`、`HaiPro OS <上游版本号>`），版本号直接取自上游 `image/product-branding.json`。
- `out/flavors/haipro/ota-manifest.json`：HaiPro 频道的 Updater 地址，形如 `https://ota.haipro.dev/taku-os/os-update/v1/haipro/{device}/{type}/{incr}`。

脚本重复执行时内容相同的文件不会重写，输出 `unchanged`。

> 为什么不直接改写 `image/product-branding.json`？上游 `image/product_branding.py` 要求 `productName` 必须为 `TakuOS`，并且 Updater/Settings 的品牌补丁、`product-branding.mk` 和发布校验都按该文件的 SHA-256 锁定。直接改名会让上游契约测试失败，也会让之后每次同步都产生冲突。因此本阶段把 HaiPro 品牌作为独立输出提供；要让 ROM 内的系统字符串也显示 HaiPro，需要在带 Android 源码的构建环境里重新生成那些锁定补丁，属于后续阶段的工作。

## 用 `sync-upstream.sh` 同步上游

```bash
flavors/haipro/sync-upstream.sh            # 拉取 upstream，能快进就快进 main，然后运行 --check 与单元测试
flavors/haipro/sync-upstream.sh --merge    # main 已分叉时生成合并提交
flavors/haipro/sync-upstream.sh --push     # 完成后推送 main 到 origin
```

脚本会在缺少时添加 `upstream` 远端（`https://github.com/Taku-OS/taku-os.git`），并把它的 push 地址设为 `DISABLED`，防止误推到上游。工作区有未提交改动时会直接退出。

## 配置自己的签名密钥与 OTA 托管地址

**私钥绝不入仓。** 仓库的结构校验会拒绝 `.pem`、`.pk8`、`.key`、`.jks`、`.keystore` 等文件，`apply-flavor.py --check` 也会扫描定制层中的私钥块、token、邮箱、手机号和内网地址。

1. **签名密钥**：在仓库之外生成自己的 release key 目录（例如放在加密磁盘或 CI 密钥库中），构建时只读挂载给 [`image/sign-release.py`](../../image/sign-release.py)。该脚本会检查 APK、APEX 和 AVB 密钥是否齐全，并替换预览构建使用的公开 AOSP 测试密钥。
2. **OTA 托管地址**：
   - 长期修改：编辑 `flavor.json` 中的 `ota.otaBaseUrl`，再运行 `apply-flavor.py` 重新生成模板并提交。
   - 临时或私有部署：不改仓库，构建时使用 `--ota-url https://<你的域名>/<路径>` 渲染。地址必须是 `https`，不能带账号密码、查询参数，也不能是 localhost、`.internal`/`.local` 或内网 IP。
   - 频道名 `ota.channel` 必须与上游的 `canary` 频道不同，避免设备误拉上游更新。
3. 托管端按 `{device}/{type}/{incr}` 路径提供与上游相同格式的 Updater 响应即可；OTA 包需用你自己的 release key 签名。

## Phase 2：任务板、心跳自主推进与远端节点

Phase 2 在 Broker 中新增 HaiPro 自有模块（全部为新文件，上游文件只做最小接线）：

- **持久化任务板** `WorkItemStore`：`workitems/list|get|add|update|done`，原子落盘、重启恢复。
- **心跳评估器** `HeartbeatEvaluator`：`heartbeat/status|evaluate|configure`，可绑定 Cron；有未结案委派或等待用户时静默，否则挑选优先级最高的事项推进，连续 3 轮（`stallLimit`）无进展自动转 `blocked` 并请求用户介入。
- **远端节点桥** `RemoteNodeBridge`：`remote/nodes|tasks|dispatch|ingest`，`https` 或显式受信任主机、HMAC-SHA256 双向签名、±5 分钟时间窗与 `eventId` 去重；回执与外部事件经第一方事件源 `remote_bridge` 进入现有事件总线。

权限：仅 root/system/shell（Agent 与 ADB）可直接调用；第三方 App 必须在权限中心获得 `taku.root` 范围。完整协议与命令见 [`docs/haipro-phase2.md`](../../docs/haipro-phase2.md)，节点部署见 [`bridge/README.md`](bridge/README.md)。

上游文件的接线改动（同步上游时可能出现的小冲突点）：`NativeBridge.java`（`haipro` op）、`TaskBroker.java`（安装一行）、`ProactiveEventSources.java`（注册 `heartbeat`、`remote_bridge` 两个来源）、`AgentOpenAccessPolicy.java` / `AgentOpenAccessProvider.java`（路由与 `taku.root` 范围），以及相应主机测试脚本的编译清单。

```bash
bash system/assistant/test-haipro-host.sh
python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'
```

## Phase 3：个人资产库、隔离小工具与晨间简报

Phase 3 继续只增不改，核心逻辑全部在新文件中：

- **个人动态资产库** `PersonalAssetStore`（`<runtime>/haipro/assets.json`，原子落盘、`0600`、损坏留存备份、重启恢复）：
  - 动态事实 `assets/facts/upsert|list|retire`：按 `(domain, key)` 覆盖写入，旧值自动归档到 `history`（最多 20 条），`retire` 软失效、`validUntil` 到期自动失效；
  - 人脉名片 `assets/cards/upsert|get|list|search|delete`：`name`、`relation`、`tags`、`channels`、`notes`、`interactions`（追加式、最多 100 条），多关键词检索；
  - 常用地点 `assets/places/upsert|list|delete`：圆形区域，`id` 与 `location_arrival` 事件的 `placeId` 对齐，可按坐标反查所在地点。
- **隔离小工具库** `MiniAppStore`（`<runtime>/haipro/miniapps/`，每个工具一个代码文件 + 一个存储文件，无共享索引）：
  - `miniapps/publish|list|read|rollback|archive`，每次发布版本号自增、保留最近 5 个版本，回滚=把旧版本重新发布为新版本；
  - HTML ≤ 256 KiB，拒绝 `<iframe`/`<frame`/`<object`/`<embed`/`<base`/`http-equiv`/`http://` 与控制字符；open-access 单次请求上限 48,000 字符，更大的页面先用 `miniapps/upload` 分块；
  - 每个工具独立 KV：`miniapps/storage/get|set|delete|list`（单值 ≤ 128 KiB、≤ 256 个 key、总量 ≤ 1 MiB）。
- **Mini Apps Panel**（`system/agent-app`）：侧栏「小工具」/ `taku-agent://mini-apps` 列出已发布工具；打开时在原生 `MiniAppActivity` WebView 沙箱中渲染（断网、无 Cookie/DOM 存储/文件访问/权限授予/新窗口/跳转），只暴露绑定到该工具 slug 的 `window.haipro.storage`，不接触任何宿主登录态或凭据。界面经签名网关的 `miniapps` 动作只能读取与操作存储，发布/回滚/归档仍归 Agent。
- **晨间简报**：`brief/context` 一次返回活跃任务板、有效事实与待联系名片；[`brief/`](brief/README.md) 定义时间表与分区并渲染唯一一条只读、默认需确认的 Cron 绑定。

权限与 Phase 2 相同：root/system/shell 直接可用，第三方 App 需 `taku.root`。完整协议、字段与错误码见 [`docs/haipro-phase3.md`](../../docs/haipro-phase3.md)。

上游文件的接线改动（同步上游时可能的小冲突点）：`AgentOpenAccessPolicy.java` / `AgentOpenAccessProvider.java`（三个前缀）、`AgentGatewayProtocol.kt` / `AgentGatewayProvider.kt` / `agent-gateway.md`（`miniapps` 动作）、`system/agent-app` 的 `native/agent.ts`、`native/assistantRoute.ts`、`chat/ChatSidebar.tsx`、`chat/chatText.ts`、`components/AgentChatScreen.tsx`、`TakuAgentModule.kt` 与模块 `AndroidManifest.xml`，以及编译 `HaiproControl.java` 的主机测试脚本清单。

```bash
bash system/assistant/test-haipro-host.sh
(cd system/agent-app && node --test src/panels/miniApps.test.mjs)
python3 flavors/haipro/brief/brief.py --check
python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'
```

## Phase 4：Taku Connect 跨网传输、持久事件拉取与受控异步派活

- **Connect 传输层** `ConnectRelayTransport`（新文件）：手机 P-256 设备密钥（`<runtime>/haipro/connect/identity.json`，`0600`，私钥不经任何接口返回）、RFC 9449 ES256 DPoP proof、session-bootstrap → exchange、内存会话缓存与剩余 ≤120 秒自动续期、401 重新引导重试一次。
- **远端节点桥扩展**：节点可配置 `"transport": "connect"`（`controlPlaneUrl` 仅 `https://`、`machineId`、`target`、`accountTokenFile`，禁止明文 token），`remote/dispatch` 与 `remote/events/poll` 透明经 Connect 转发，原有 HMAC 端到端签名不变；新增 `remote/connect/identity`（公钥 JWK / 配对状态 / 注册）与 `remote/events/poll`（持久游标拉取，逐条送入 `remote/ingest` 同一验签去重入总线流程，可配 `pollSeconds` 后台拉取）。
- **Mac 桥接服务**：默认只监听 `127.0.0.1`；SQLite 持久游标事件队列（`GET /v1/events`、`POST /v1/events/emit`、`emit` 子命令）；默认回执入队；`template.run` 受控异步任务模板（本地配置、默认关闭、目录白名单、超时与输出截断、并发上限）。

权限与之前相同（`remote/*` 已在 Phase 2 路由并由 `taku.root` 门控），本阶段没有新增上游接线点，只在编译 `RemoteNodeBridge.java` 的主机测试脚本清单中加入 `ConnectRelayTransport.java`；`apply-flavor.py` 的敏感信息扫描不再把回环地址本身当作内网地址。完整协议见 [`docs/haipro-phase4.md`](../../docs/haipro-phase4.md)，Mac 端挂接与配对流程见 [`bridge/README.md`](bridge/README.md)。

```bash
bash system/assistant/test-haipro-host.sh
python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'
```

## 感知层（Ambient）接入 single chat

Broker 新增 `AmbientEventHub` / `AmbientEventStore`（新文件），把手机本机与 Mac 节点的感知事件统一成一种标准事件（`id`、`source`、`category`、`sender`、`channel`、`title`、`summary`、`priority`、`timestamp`、`dedupeKey`、`origin`、`metadata`），按主人在 `ambient/config` 里写的规则决定去向，并统一投递到 TAKU 的 **single chat**（主单聊线程）：

- **输入**：手机端复用现有第一方事件源（通知监听：微信 / 企业微信 / 飞书等 IM 与其它 App 通知、短信、未接来电、到达地点、驾驶 / 充电 / 蓝牙等设备状态、日程、截图与下载），在各源自己的规范化与安全规则之后旁路进入 Hub；Mac mini 经 `haipro-connect` / `remote/events/poll` 推送 `topic: "ambient.event"` 的连接器事件，验签、时间窗与去重通过后汇入同一个 Hub；受信任调用方可用 `ambient/ingest` 直接注入。
- **降噪**：总开关与按来源开关、规则（来源、包名、来源节点、发送者 / 会话 glob 白名单、关键词、最低优先级，首条命中生效，`drop` 可静音）、无规则时的优先级阈值（默认 `high`）、去重窗口（默认 2 分钟，重复合并计数）、静默时段（可跨午夜）、同一会话唤醒冷却（默认 5 分钟）与每小时唤醒上限（默认 6 次）。未投递的事件只进内存环形缓冲（200 条，`ambient/recent` 查阅，重启即清空，正文从不落盘）。
- **投递**：复用事件总线，在目标会话上维护两个用户绑定：`ambient`/`wake`（`wake_agent`，立即唤醒、预授权、默认只读）与 `ambient`/`inject`（`inject_only`，静默进入下一轮上下文）。载荷带 `[感知·微信]` 这类来源标签，按不可信数据呈现。默认 `followMainThread`：Assistant 在切换 TAKU 主会话、Assistant 进程启动、以及聊天/Home/侧键加载主会话时都会通知 Hub（去重，最多 10 分钟重发一次），绑定随之迁移；Hub 持久记住最近一次上报的主会话，Broker 重启时若目标为空会自动绑定它。
- **防循环**：Hub 不接收自己的 `ambient` 源与 `subagent` / `heartbeat` / `remote_bridge`；Taku 自身通知在进入 Hub 前即被丢弃；`ambient` 只能由 Broker 发布、只能由主人绑定；唤醒轮默认只读，总线对同一会话一次只跑一个事件任务，再加冷却与每小时上限。
- **规则全部外置**：仓库里没有任何群名、联系人或私人地址，规则只来自主人的 `ambient/config` 调用，持久化在 `<runtime>/haipro/ambient.json`（`0600`）。

上游文件接线点：`ProactiveEventSources.java`（`ambient` 源与旁路）、`HaiproControl.java`（路由、安装、共享远端事件钩子）、`AgentOpenAccessPolicy.java` / `AgentOpenAccessProvider.java`（`ambient/` 前缀）、`MainThread.kt`（主会话变更通知），以及主机测试脚本的编译清单。完整协议见 [`docs/haipro-ambient.md`](../../docs/haipro-ambient.md)，技能用法见 `haipro-personal-workflow` §10，Mac 端用 `haipro-node-bridge.py ambient` 发送。

```bash
bash system/assistant/test-haipro-host.sh
bash system/assistant/test-proactive-events-host.sh
python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'
```

## HaiPro Suite 桌面应用（`apps/`）

[`apps/`](apps/README.md) 里是五款独立的原生 APK：HaiPro 日报（`brief/context`）、记忆（`assets/*`，可直接新增和修改事实与名片）、白板（全屏墨水画板，快照导出为 PNG）、指挥台（`delegate/*`、`workitems/list`、`ambient/recent`、`ota/status|check`）和工具库（`miniapps/*`，沙箱与 `MiniAppActivity` 一致）。每款应用第一次打开时，需要你在应用权限页为它打开 `taku.root`，在此之前不显示任何数据。`bash flavors/haipro/apps/build-suite.sh` 在 Mac 上用 SDK 命令行工具编出五个已签名的 APK，每个约 40 KB；`bash flavors/haipro/apps/test-host.sh` 运行共享核心测试，以及对真实 `HaiproControl` 的契约测试。

## WeType keyboard

After first boot, unlock the device and install WeType from its official
distribution channel. Select it as the current Android user's default keyboard
with the setup script. Pass a locally obtained APK as the optional second
argument to install it in the same step.

```sh
bash flavors/haipro/setup-wetype.sh DEVICE_SERIAL
bash flavors/haipro/setup-wetype.sh DEVICE_SERIAL /path/to/local-wetype.apk
```

The script enables and selects `com.tencent.wetype/.plugin.hld.WxHldService`
through Android's input method service. It verifies both secure settings and
preserves other enabled keyboards. The public image uses the platform keyboard
until WeType is installed and selected. Keep the APK outside the repository.

## 自托管 HaiPro Connect（`connect/`）

[`connect/`](connect/README.md) 是一个独立的 Go module，提供 `haipro-connect-server`（控制面 + 中继，单二进制，状态存于 `0600` 文件）和 `haipro-connect`（桌面守护进程 + Loopback Gate + CLI）。它与 Phase 4 的 `ConnectRelayTransport` 协议完全兼容，手机端零改动，把节点的 `controlPlaneUrl` 指向自己的服务器即可。Gate 只转发到 `127.0.0.1` / `::1` 白名单 target，并在本机再次校验会话 token 和 DPoP proof。`python3 flavors/haipro/connect/e2e/four_way.py` 会跑一次 Java → Go server → Go daemon → Python bridge 的四端真进程联调。协议与安全边界见 [`docs/haipro-connect.md`](../../docs/haipro-connect.md)。
