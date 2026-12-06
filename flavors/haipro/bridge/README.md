# HaiPro 远端节点桥接服务（`haipro-node-bridge.py`）

HaiPro OS Phase 2 让手机上的 Broker 把小型异步任务派发到你自己的另一台机器（Mac mini 或任意 Linux 主机），并把执行回执、外部连接器事件签名后送回手机，进入现有的主动事件总线（去重、防抖、免打扰、Proposal 确认）。

Phase 4 起，桥接服务默认只监听 `127.0.0.1`，作为 Taku Connect 桌面守护进程的本地 loopback target：手机经 Connect 中继访问它，Mac 不需要端口映射、VPN 或公网证书。回执与外部事件写入**持久游标事件队列**（SQLite，重启不丢），由手机按游标拉取（`remote/events/poll`）。协议细节见 [`docs/haipro-phase4.md`](../../../docs/haipro-phase4.md)。

本目录是**参考实现**：只用 Python 3 标准库，零第三方依赖，单文件即可部署。

| 端点 | 说明 |
| --- | --- |
| `GET /health` | 存活检查，返回节点 ID 与已启用任务名，不含任何密钥 |
| `POST /v1/tasks/dispatch` | 手机签名派发的任务。验签、防重放、任务白名单校验后立即返回 `202`，任务在后台执行 |
| `GET /v1/tasks/<taskId>` | 签名查询任务状态和结果（轮询用；`template.run` 的完整输出只保存在本机这里） |
| `GET /v1/events?after=<seq>&limit=<n>` | 签名拉取持久事件队列：按递增整数游标返回事件与 `nextCursor`，整个应答再用 `RESPONSE` 方法签名，中继无法篡改、丢弃或移动游标 |
| `POST /v1/events/emit` | 签名写入一条外部连接器事件（本机 GitHub / 飞书 / 微信等适配脚本使用），自动封装为标准事件入队 |

## 安全边界

- **签名**：双向统一 HMAC-SHA256。签名原文为 `"v1\n" + 时间戳 + "\n" + 方法 + "\n" + 路径 + "\n" + sha256hex(body)`，请求头 `X-HaiPro-Timestamp`（Unix 秒）、`X-HaiPro-Signature: v1=<hex>`、`X-HaiPro-Node`（节点 ID）。时间窗 ±5 分钟，每个 `eventId` 只接受一次（去重记录保留时间长于时间窗，过窗的旧请求直接因时间戳被拒）。
- **任务白名单**：只有 `--tasks` 列出的任务会执行：
  - `echo`：回显，用于联调；
  - `system.status`：系统、负载、磁盘余量；
  - `notes.search`：只在 `--notes-dir` 内搜索 `.md/.txt/.org`，跳过指向目录外的符号链接；
  - `command.run`：只能运行 `--commands-file` 里由你预先定义的绝对路径 argv，不经过 shell，调用方不能传参数，20 秒超时，输出截断；
  - `template.run`（Phase 4，默认关闭）：只运行 `--templates-file` 中显式 `"enabled": true` 的模板，工作目录必须落在模板白名单内（解析符号链接后判断），每个模板独立的超时上限与输出字节截断，同时最多 `--max-running` 个；详见下文「受控异步任务模板」。
- **密钥**：只从 `--secret-file`（必须是仅属主可读写，否则拒绝启动）或环境变量 `HAIPRO_NODE_SECRET` 读取，至少 32 个字符。程序不打印、不记录、不发送密钥；访问日志只记录方法和路径。
- **监听地址**默认 `127.0.0.1`（只接受本机连接）。推荐用 Taku Connect 中继访问（见下文）；也可以放在 TLS 反向代理之后直连（手机端要求 `https://`），或使用你自己的私有组网并在手机配置里把该主机名显式加入 `trustedHosts` 才允许 `http://`。监听非回环地址时启动会打印警告。
- **事件队列**：`<--state-dir>/events.sqlite3`（默认 `~/.haipro-bridge/`，目录 `0700`、文件 `0600`），`seq` 只增不复用，同一 `eventId` 只入队一次，默认保留最近 10,000 条（`--events-retain`）。

## 部署（Mac mini / Linux）

```bash
# 1. 生成密钥，直接写入仅属主可读的文件（不要贴进聊天、工单或仓库）
umask 077
mkdir -p ~/.haipro-bridge
python3 flavors/haipro/bridge/haipro-node-bridge.py gen-secret > ~/.haipro-bridge/mac-mini.key

# 2. 启动（示例：只读回显、系统状态和笔记搜索）
python3 flavors/haipro/bridge/haipro-node-bridge.py --node-id mac-mini \
  --secret-file ~/.haipro-bridge/mac-mini.key \
  serve --port 8787 --tasks echo,system.status,notes.search --notes-dir ~/Notes \
  --deliver adb --adb-serial <设备序列号>
```

- `--deliver queue`（默认）：回执写入持久事件队列，手机通过 `remote/events/poll`（或节点的 `pollSeconds` 后台拉取）收取。
- `--deliver adb`：任务完成后通过 `adb shell content call ... --method remote/ingest` 把签名回执送回手机（需要该机器能 adb 连接手机）。
- `--deliver outbox`：回执写到 `~/.haipro-bridge/outbox/`（目录 `0700`、文件 `0600`），稍后用 `flush` 子命令推送：
  `python3 haipro-node-bridge.py --node-id mac-mini --secret-file ~/.haipro-bridge/mac-mini.key flush --adb-serial <序列号>`
- 常驻运行可用 macOS `launchd` 或 Linux `systemd --user`；把密钥文件路径写进服务配置即可，不要把密钥本身写进 plist/unit 文件。

`command.run` 的命令文件示例（只允许绝对路径，按名字调用）：

```json
{
  "disk-report": ["/bin/df", "-h"],
  "repo-status": ["/usr/bin/git", "-C", "/srv/projects/notes", "status", "--short"]
}
```

## 经 Taku Connect 跨网访问（推荐）

Connect 让手机通过标准 443 HTTPS 访问 Mac 上 `127.0.0.1` 的服务，不需要 VPN 槽位。HaiPro 在其上叠加原有 HMAC 端到端签名：中继只负责转发，伪造不了任务，也篡改不了事件。

1. **Mac：启动桥接服务**（只监听本机）：

   ```bash
   python3 flavors/haipro/bridge/haipro-node-bridge.py --node-id mac-mini \
     --secret-file ~/.haipro-bridge/mac-mini.key \
     serve --port 8787 --tasks echo,system.status,template.run \
     --templates-file ~/.haipro-bridge/templates.json
   ```

2. **Mac：把桥接服务挂为 Connect target**（自托管时使用本仓库的 [`haipro-connect`](../connect/README.md)：`haipro-connect targets add haipro http://127.0.0.1:8787`）。按 taku-connect 守护进程的文档完成本机配对（在已登录的手机或网页上确认配对码），并新增一个 target（名称满足 `[a-z0-9]{1,16}`，例如 `haipro`）指向 `127.0.0.1:8787`。在 Connect 机器列表里记下这台机器的 `machineId`。
3. **手机：放置凭据**（ADB root，全部 `0600`，不经剪贴板）：
   - HaiPro 节点共享密钥：同下文「手机端配对」；
   - Connect 账号 token：写入 `/data/local/agentos/runtime/haipro/secrets/connect-account.token`。它只用于向控制面注册设备公钥和申请会话引导码，过期后替换文件即可。
4. **手机：写节点配置**（`remote-nodes.json`，`0600`）：

   ```json
   {
     "schema": "haipro.remote-nodes/1",
     "nodes": [
       {
         "id": "mac-mini",
         "label": "Mac mini（Connect）",
         "transport": "connect",
         "controlPlaneUrl": "https://connect.example.com",
         "machineId": "<Connect 机器 ID>",
         "target": "haipro",
         "accountTokenFile": "/data/local/agentos/runtime/haipro/secrets/connect-account.token",
         "tasks": ["echo", "system.status", "template.run"],
         "secretFile": "/data/local/agentos/runtime/haipro/secrets/mac-mini.key",
         "pollSeconds": 60
       }
     ]
   }
   ```

   `controlPlaneUrl` 换成你自己的控制面地址，必须是 `https://`。Connect 节点不能写 `url`，配置里也不能出现任何明文 token。
5. **手机：注册设备公钥并验证**：

   ```bash
   URI=content://org.agentos.assistant.open-access
   adb shell content call --uri $URI --method remote/connect/identity --arg "'{\"register\":\"mac-mini\"}'"
   adb shell content call --uri $URI --method remote/nodes
   adb shell content call --uri $URI --method remote/events/poll --arg "'{\"nodeId\":\"mac-mini\"}'"
   ```

   第一次调用会生成手机的 P-256 设备密钥（私钥只存于 Broker 的 `connect/identity.json`，`0600`，任何接口都不返回），把公钥 JWK 注册到控制面，并保存返回的 `clientKeyId`。之后每次访问自动完成 session-bootstrap → exchange → DPoP 请求，会话 token 只保存在内存中，剩余有效期不足 120 秒时自动续期。

## 受控异步任务模板（`template.run`）

模板文件放在本机、**绝不入仓**，组或其他用户可写时拒绝加载。只有 `"enabled": true` 的条目生效：

```json
{
  "schema": "haipro.node-templates/1",
  "templates": {
    "repo-test": {
      "enabled": true,
      "description": "运行项目测试",
      "argv": ["/usr/bin/make", "test"],
      "allowedCwds": ["/srv/src/app"],
      "defaultCwd": "/srv/src/app",
      "timeoutSeconds": 600,
      "maxOutputBytes": 65536
    }
  }
}
```

- 手机派发 `{"task":"template.run","input":{"template":"repo-test","cwd"?}}`。模板名或目录不合法时，派发当场返回 `403`（`TEMPLATE_NOT_ALLOWED` / `CWD_NOT_ALLOWED`），不会执行。
- 子进程不经 shell，stdin 为空，环境里去掉所有 `HAIPRO_*` 变量（共享密钥不外泄）；超时会杀掉整个进程组；输出只保留末尾 `maxOutputBytes` 字节。
- 完成后结构化回执（退出码、是否超时、耗时、输出末尾 2000 字符）写入事件队列。手机拉取后自动解除对应任务板事项的 `delegateRef`，并通过事件总线唤醒绑定的会话。

## 外部适配器写入事件（`emit`）

本机脚本（GitHub、飞书、微信等适配器）用 `emit` 子命令把事件写进队列，签名由脚本自动完成，手机下次拉取时收到：

```bash
python3 flavors/haipro/bridge/haipro-node-bridge.py --node-id mac-mini --secret-file ~/.haipro-bridge/mac-mini.key \
  emit --topic github.pr --summary "PR #12 请求你评审" --data '{"repo":"app","number":12}' --event-id evt-gh-app-12-review
```

`--event-id` 用于幂等重试：同一个 ID 只入队一次。不传时由请求签名派生，重放的请求也只算一条。


## 感知事件（`ambient`）

Mac 端的微信 / 飞书感知、订阅或算力配额告警、后台任务完成等，用 `ambient` 子命令写成 `topic: "ambient.event"` 的事件，手机端 `AmbientEventHub` 验签去重后按主人的规则投递到 single chat（见 [`docs/haipro-ambient.md`](../../../docs/haipro-ambient.md)）：

```bash
python3 haipro-node-bridge.py --node-id mac-mini --secret-file ~/.haipro-bridge/secret \
  ambient --source quota --category subscription --title "Model quota at 90%" --priority high --dedupe-key quota-weekly-90
```

字段与手机端一致：`--source`（默认 `mac_bridge`，不能是 `ambient`）、`--category`、`--sender`、`--channel`、`--title`、`--summary`（二者至少一个）、`--priority`（`low|normal|high|urgent`）、`--dedupe-key`、`--metadata`（≤16 个标量的 JSON 对象）、`--event-id`。本地校验失败返回 `AMBIENT_SOURCE_INVALID`、`AMBIENT_PRIORITY_INVALID`、`AMBIENT_EVENT_EMPTY`、`AMBIENT_DEDUPE_KEY_INVALID`、`AMBIENT_METADATA_INVALID`。
## 手机端配对

手机端节点配置只存在于 Broker 的受保护目录 `/data/local/agentos/runtime/haipro/`（Broker 以 root 运行，文件必须 `0600`，组或其他用户可读的配置会被拒绝）。在 ADB root 下写入：

```bash
adb root
adb shell mkdir -p /data/local/agentos/runtime/haipro/secrets
# 密钥：从 Mac 的密钥文件直接推送，不经过剪贴板
adb push ~/.haipro-bridge/mac-mini.key /data/local/agentos/runtime/haipro/secrets/mac-mini.key
adb shell chmod 700 /data/local/agentos/runtime/haipro/secrets
adb shell chmod 600 /data/local/agentos/runtime/haipro/secrets/mac-mini.key
```

`/data/local/agentos/runtime/haipro/remote-nodes.json`（同样 `chmod 600`）：

```json
{
  "schema": "haipro.remote-nodes/1",
  "trustedHosts": [],
  "nodes": [
    {
      "id": "mac-mini",
      "label": "Mac mini",
      "url": "https://bridge.example.org",
      "tasks": ["echo", "system.status", "notes.search"],
      "secretFile": "/data/local/agentos/runtime/haipro/secrets/mac-mini.key"
    }
  ]
}
```

规则：

- `url` 必须是 `https://`；只有出现在 `trustedHosts` 里的主机名才允许 `http://`。URL 不能带账号密码、查询参数或片段。
- 密钥只能通过 `secretFile`（仅属主可读的文件）或 `secretEnv`（Broker 进程环境变量名）引用；配置里直接写 `secret`/`key`/`token` 会被拒绝。
- 手机端 `tasks` 是第一道白名单，桥接服务的 `--tasks` 是第二道，两边都允许的任务才会执行。

验证配置（不会返回任何密钥）：

```bash
adb shell content call --uri content://org.agentos.assistant.open-access --method remote/nodes
```

## 使用

```bash
URI=content://org.agentos.assistant.open-access
# 派发任务并挂到任务板事项上（该事项的 delegateRef 会自动设置，心跳在回执到来前保持静默）
adb shell content call --uri $URI --method remote/dispatch \
  --arg '{"nodeId":"mac-mini","task":"notes.search","input":{"query":"合同草稿"},"workItemId":"wi_1"}'
adb shell content call --uri $URI --method remote/tasks

# 从 Mac 推送一条外部连接器事件到手机（--print 只打印 adb 命令，不执行）
python3 flavors/haipro/bridge/haipro-node-bridge.py --node-id mac-mini --secret-file ~/.haipro-bridge/mac-mini.key \
  push --topic mail.vip --summary "会计发来新邮件" --data '{"count":1}' --adb-serial <序列号>
```

回执和事件以 `remote_bridge` 来源进入事件总线，匹配键是节点 ID。`remote_bridge` 只能由用户界面授权订阅（Agent 不能给自己开外部数据源），例如：

```bash
adb shell content call --uri $URI --method events/set \
  --arg '{"threadId":"<会话ID>","source":"remote_bridge","matchKey":"mac-mini","cadence":"immediate"}'
```

## 测试

```bash
python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'   # 含本桥接服务的单元、事件队列、模板执行器与 HTTP 端到端测试
bash system/assistant/test-haipro-host.sh                             # 手机端 Broker 主机测试（含 Connect/DPoP 与共享 HMAC 向量）
```
