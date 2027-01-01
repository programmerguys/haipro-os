# HaiPro 远端节点桥接服务（`haipro-node-bridge.py`）

HaiPro OS Phase 2 让手机上的 Broker 把小型异步任务派发到你自己的另一台机器（Mac mini 或任意 Linux 主机），并把执行回执、外部连接器事件签名后送回手机，进入现有的主动事件总线（去重、防抖、免打扰、Proposal 确认）。

Phase 4 起，桥接服务默认只监听 `127.0.0.1`，作为 Taku Connect 桌面守护进程的本地 loopback target：手机经 Connect 中继访问它，Mac 不需要端口映射、VPN 或公网证书。回执与外部事件写入**持久游标事件队列**（SQLite，重启不丢），由手机按游标拉取（`remote/events/poll`）。协议细节见 [`docs/haipro-phase4.md`](../../../docs/haipro-phase4.md)。

本目录是**参考实现**：只用 Python 3 标准库，零第三方依赖，单文件即可部署。

| 端点 | 说明 |
| --- | --- |
| `GET /health` | 存活检查，返回节点 ID 与已启用任务名，不含任何密钥 |
| `POST /v1/tasks/dispatch` | 手机签名派发的任务。验签、防重放、任务白名单校验后立即返回 `202`，任务在后台执行；`delegate.*` 委派任务则同步返回签名结果（见「多台 Mac 异步委派」） |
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
  - `template.run`（Phase 4，默认关闭）：只运行 `--templates-file` 中显式 `"enabled": true` 的模板，工作目录必须落在模板白名单内（解析符号链接后判断），每个模板独立的超时上限与输出字节截断；默认不限同时运行数，`--max-running N`（N>0）可选设上限；详见下文「受控异步任务模板」。
  - `sessions.list` / `sessions.read` / `sessions.send` / `sessions.stop`（默认关闭）：只运行 `--session-providers-file`（`0600`）里登记的会话命令，绝对路径 argv、不经过 shell，参数值逐项校验且不能以 `-` 开头，消息正文只走标准输入，同步签名应答；`send`/`stop` 还要求该来源配置了 `sendArgv`/`stopArgv`，否则该来源只读（见下文「跨端查阅与调度会话」）；也可以用 `--session-sources claude,codex,t3` 打开内置的只读扫描器（不需要来源文件）；
  - `delegate.adopt`（默认关闭，需要 `--session-sources` 和 `native` 引擎）：把扫描到的外部会话转成本机 HaiPro 原生任务继续聊，原工具一字不写（见下文「全源会话扫描与续聊接管」）；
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

## 多台 Mac 异步委派（`delegate.*`）

手机可以像派活给同事一样，把较长的编码或电脑工作交给你自己某台 Mac，并点名由谁来做：`provider`（`claude` / `codex` / `gemini` / `auto`）、具体 `model`、推理强度 `effort`（`low` / `medium` / `high` / `max`），以及在 Mac 上怎么跑 `backend`（`t3` = 该 Mac 的 T3 Server，`cli` = 本机 Agent CLI 如 `claude`、`codex`、`agy`，默认 `auto` = 配了 T3 Server 就用它，否则降级到 CLI；另有显式的 `native` = 不依赖 T3 的原生流式多轮执行器，见 1c）。`delegate/start` 立即返回 `taskId`，手机不用等；Mac 干完后自动往事件队列写一条签名的 `delegate.result`，手机拉取后更新任务状态，并唤醒手机上的主单聊（Single Chat）汇报结果。

每台 Mac 各跑一个独立的桥接服务、用各自的 `--node-id` 和密钥，例如常开的 `mac-mini` 和随身的 `macbook-air`。

### 1. 每台 Mac：Agent 运行器文件（只放在本机，不要提交到仓库）

`~/.haipro-bridge/runners.json`（`chmod 600`，组或其他用户可写会被拒绝）：

```json
{
  "schema": "haipro.delegate-runners/1",
  "runners": {
    "claude": {"argv": ["/usr/local/bin/claude", "-p", "{prompt}"], "modelArgv": ["--model", "{model}"],
               "defaultTimeoutSec": 1800, "maxTimeoutSec": 7200, "description": "Claude Code, non-interactive"},
    "codex":  {"argv": ["/usr/local/bin/codex", "exec", "-"], "promptVia": "stdin", "modelArgv": ["-m", "{model}"],
               "effortArgv": ["-c", "model_reasoning_effort={effort}"], "maxTimeoutSec": 7200},
    "agy":    {"provider": "gemini", "argv": ["/usr/local/bin/agy", "run", "-"], "promptVia": "stdin", "modelArgv": ["--model", "{model}"]}
  }
}
```

- `provider`（`claude` / `codex` / `gemini`）说明这个运行器属于哪一家；不写时按运行器名推断（`claude`、`codex`，`agy` / `antigravity` 归 `gemini`）。手机只传 `provider` 不传 `runner` 时，选该厂商第一个启用的运行器；`provider: "auto"` 选文件里第一个。同时传了 `runner` 和不一致的 `provider` 会被拒绝（`RUNNER_PROVIDER_MISMATCH`）。
- `effortArgv`（占位符 `{effort}`）只在手机传了 `effort` 时追加；运行器没配它时 `effort` 不会生效，回执里的 `effort` 也是空串（不假装生效）。

- `argv[0]` 必须是绝对路径（换成你本机 `which claude` 的结果）；不经过 shell。
- 防参数注入：经 argv 传入的提示词不能以 `-` 开头，标题也不能（否则被拒，`DELEGATE_PROMPT_INVALID` / `DELEGATE_TITLE_INVALID`）。最好把 `{prompt}` 放在一个取值选项后面（如 `-p {prompt}`），或用 `"promptVia": "stdin"`，这样提示词也不会出现在本机 `ps` 输出里。
- 占位符只有 `{prompt}`、`{model}`、`{cwd}`、`{title}`、`{taskId}`、`{effort}`，每个只替换一次，提示词里出现的花括号不会被再次展开。`"promptVia": "stdin"` 时提示词写入标准输入，`argv` 里不能再有 `{prompt}`。
- `modelArgv` 只在手机传了 `model` 时追加；运行器没配 `modelArgv` 时传 `model` 会被拒绝（`DELEGATE_MODEL_UNSUPPORTED`）。
- 超时 30 秒到 4 小时；手机请求的 `timeoutSec` 不能超过该运行器的 `maxTimeoutSec`。
- 子进程继承桥接服务的环境，但去掉所有 `HAIPRO_*` 变量（共享密钥不会传给 Agent）。Agent CLI 自己的登录状态（如 `~/.claude`）照常使用。

### 1b. 每台 Mac（可选）：T3 Server 引擎配置（只放在本机，权限必须 `0600`）

Mac 上跑着 T3 Code 的 T3 Server 时，委派任务可以直接在它上面开线程：手机端同一个任务卡能看到 T3 线程 ID，T3 自己的界面里也能接着看、接着聊。`~/.haipro-bridge/t3.json`（`chmod 600`；组或其他用户可读写都会被拒绝，`T3_CONFIG_PERMISSIONS`）：

```json
{
  "schema": "haipro.delegate-t3/1",
  "transport": "cli",
  "t3Argv": ["/usr/local/bin/t3"],
  "defaultProjectId": "<T3 项目 ID，或项目内的一个绝对路径>",
  "providerMap": {"claude": "claudeAgent", "codex": "codex", "gemini": "antigravity"},
  "defaultModels": {"claude": "<默认 Claude 模型 ID>", "gemini": "<默认 Gemini 模型 ID>"},
  "defaultProvider": "claude",
  "interruptArgv": ["/usr/local/bin/<你的中断脚本>", "{threadId}"],
  "pollSeconds": 5,
  "defaultTimeoutSec": 3600,
  "maxTimeoutSec": 14400
}
```

- `transport: "cli"`：用 T3 Code 自带的公开命令行，`t3 thread start --json --title <标题> [--provider <实例> --model <模型>] <项目> -`（提示词走标准输入，绝不进 argv）启动，之后每 `pollSeconds` 秒 `t3 thread show --json --messages 3 <threadId>` 跟踪，直到线程 `completed` / `failed` / `interrupted`，最新一条助手消息作为 `summary`。`t3Argv[0]` 必须是绝对路径（`which t3`）；可选 `baseDir` 对应 `--base-dir`。
- `transport: "jsonrpc"`：改为向 `t3Endpoint` POST JSON-RPC 2.0，方法 `thread.start`（`{project, message, title, provider?, model?, effort?}` → `{threadId, status?}`）、`thread.show`（`{threadId, messages}` → 与 `t3 thread show --json` 同形的 `{thread:{status,...}, messages:[...]}`）、`thread.interrupt`（`{threadId}`）。适合在 T3 Server 前放一个只开放这三个方法的小适配器。`t3Endpoint` 只接受本机回环 `http://127.0.0.1|localhost|[::1]` 或 `https://`（否则 `T3_ENDPOINT_NOT_LOOPBACK`）；`t3TokenFile` 指向 `0600` 的令牌文件，每次调用时读取，以 `Authorization: Bearer` 发送，从不写日志、数据库或回执。
- `providerMap`：手机侧厂商名到 T3 provider 实例 ID 的映射（键也接受 `claudeAgent`、`antigravity` 这类别名）。没映射的厂商在 `backend:"auto"` 时自动降级到 CLI 运行器，显式 `backend:"t3"` 则返回 `T3_PROVIDER_NOT_MAPPED`。
- `defaultModels`：手机没给 `model` 时的默认模型（T3 要求 `--provider` 与 `--model` 成对出现，两者都缺时 `T3_MODEL_REQUIRED`）。`provider:"auto"` 且没有 `defaultProvider` 时不传 provider/model，由 T3 项目的默认模型决定。
- 工作目录：手机传了 `cwd`（或 `workspace`）时必须落在 `--allowed-roots` 内，并作为 T3 的项目参数（T3 接受项目内的路径）；否则用 `defaultProjectId`。
- `effort`：`jsonrpc` 原样传给 `thread.start`；`cli` 只有配置了 `effortArgv`（占位符 `{effort}`）时才追加，否则不生效且回执为空串。
- 取消：`jsonrpc` 调 `thread.interrupt`；`cli` 用 `interruptArgv`（占位符只有 `{threadId}`）。没配 `interruptArgv` 时手机端照样记为 `cancelled`，但摘要会如实写明「the T3 thread was left to finish」，T3 线程本身不会被停掉（`/health` 的 `delegate.t3.cancel` 为 `false`）。
- 启动在后台进行：`delegate.start` 立刻返回 `status:"queued"`，T3 线程建好且开始工作后变为 `running`，`remoteThreadId` 随状态查询和最终事件回传。T3 Server 不可达时连续 5 次失败才判失败（`T3_UNREACHABLE`），启动失败记为 `T3_START_FAILED: <错误码>`。
- 桥接服务重启后，仍在进行中的 T3 委派会按记录里的 `remoteThreadId` 继续跟踪（CLI 子进程则如前关闭为 `BRIDGE_RESTARTED`）。

### 1c. 原生流式多轮执行器（`backend: "native"`，零 T3 依赖）

不装 T3 Server 也能得到「实时看进展、接着聊、每个任务一个隔离工作区」：桥接服务直接启动本机 Agent CLI，边跑边解析它的结构化输出。只有手机显式传 `backend: "native"` 才会走这条路；`auto` 与旧调用的行为完全不变。协议解析、错误分类、进程树回收与 worktree 生命周期参考了开源项目 [pingdotgg/t3code](https://github.com/pingdotgg/t3code)（MIT License）的设计，代码是独立的 Python 实现，见 `haipro_native_runner.py`（与本脚本放在同一目录；缺了它时 `native` 返回 `NATIVE_UNAVAILABLE`，其余引擎照常）。

**运行器文件里加 `stream`**（同一个 `runners.json`，示例路径都换成你本机 `which` 的结果）：

```json
{
  "schema": "haipro.delegate-runners/1",
  "runners": {
    "claude-live": {"provider": "claude", "stream": "claude", "promptVia": "stdin",
      "argv": ["/usr/local/bin/claude", "-p", "--output-format", "stream-json", "--verbose", "--include-partial-messages"],
      "resumeArgv": ["/usr/local/bin/claude", "-p", "--output-format", "stream-json", "--verbose", "--include-partial-messages",
                     "--resume", "{sessionId}"],
      "modelArgv": ["--model", "{model}"]},
    "codex-live": {"provider": "codex", "stream": "codex", "promptVia": "stdin",
      "argv": ["/usr/local/bin/codex", "exec", "--json", "-"],
      "resumeArgv": ["/usr/local/bin/codex", "exec", "--json", "resume", "{sessionId}", "-"]},
    "agy-live": {"provider": "gemini", "stream": "acp", "promptVia": "acp",
      "argv": ["/usr/local/bin/<你的 ACP 模式 Agent>", "<它的 ACP 参数>"], "acpPermission": "reject"}
  }
}
```

- `stream`：`claude`（Claude Code `stream-json`：`system/init` 与 `result` 里的 `session_id`、`assistant` 的文本与 `tool_use`、`user` 的 `tool_result`、`stream_event` 的增量文本，增量与完整消息不会重复记录）、`codex`（`codex exec --json` 的 `thread.started` / `item.*` / `turn.*`，也认旧版 `{"msg": …}` 格式）、`acp`（Agent Client Protocol，例如 Antigravity 的 ACP 模式：桥接服务作为客户端发 `initialize` → `session/new` 或 `session/load` → `session/prompt`；不向 Agent 提供文件系统和终端，权限请求默认拒绝，`"acpPermission": "allow"` 才放行）或 `text`（任意 CLI，每行当作文本）。`"acpPermission": "ask"` 让权限请求先问手机，见 1e。
- `resumeArgv`：续聊时用的整条 argv，必须含 `{sessionId}`（不允许出现在 `argv` 里）；会话 ID 必须形如 `[A-Za-z0-9][A-Za-z0-9_.:@-]*`，不会被当成选项。ACP 不需要它（用 `session/load` 续聊，并丢弃 Agent 在加载时回放的旧消息）；`text` 不能续聊。
- 提示词始终走标准输入（`promptVia: "stdin"`）或 ACP 协议（`promptVia: "acp"`），不进 argv，不经 shell。
- 每个子进程用独立会话组启动（`start_new_session`）。取消、超时：先对整个进程组和已经 `setsid` 脱离进程组的子孙进程发 `SIGTERM`，宽限 3 秒后 `SIGKILL`；子孙进程按「pid + 启动时间」识别，pid 被系统复用时绝不误杀。Agent 已经给出最终结果却迟迟不退出时同样回收。桥接服务重启后，上次遗留的原生运行会先被关闭为 `BRIDGE_RESTARTED`，再按记录的 pid + 启动时间把仍在跑的进程树收掉。
- 错误按固定类别归类（不回传原文里的路径或密钥）：`rate_limit`、`overloaded`、`auth`、`context_limit`、`max_turns`、`resume_not_found`、`network`、`execution_error`、`timeout`、`provider_error`，失败时 `summary` 以类别开头，`done` 事件带 `errorCode`。

**多轮续聊**：每次运行记录 Agent 自己的会话 ID（`providerSessionId`）。上一轮结束后（`completed` / `failed` / `cancelled` 都可以），`delegate.send {taskId, prompt, turn?}` 在同一会话里接着聊：Claude 用 `--resume <id>`，Codex 用 `exec resume <id>`，ACP 用 `session/load`。`turn` 填期望的新轮次（第二轮填 `2`），手机重发同一条消息只会得到原记录 + `duplicate`，不会多跑一轮。每一轮结束各发一条 `delegate.result`（第一轮 `eventId` 不变，之后为 `dlg-<taskId>-t<轮次>-<status>`，`data` 多了 `turn`、`canContinue`、`lastEventSeq`）。

**实时进展**：每一轮的输出都写进 `delegate.sqlite3` 的 `delegate_events` 表（同一任务内 `seq` 单调递增，跨轮次不重置）：`status`（`queued` / `worktree_ready` / `running` / `init` / `plan` / `permission` / `cleanup`）、`text_delta`（增量文本，约 0.3 秒或 800 字合并成一条，避免逐 token 写库）、`tool_call`（工具名与参数摘要）、`tool_result`（是否出错与输出摘要，各最多 600 字）、`error`（类别 + 摘要）、`done`（本轮状态、摘要、会话 ID、退出码、费用或 token 用量、worktree 状态）。每个任务最多保留 4000 条，超出后只保留 `status` / `error` / `done`。两种读法：

- `delegate.events {taskId, afterSeq?, limit?≤200, waitMs?≤8000}`：增量拉取 `afterSeq` 之后的事件；`waitMs` 是长轮询，有新事件立即返回。结果 `{events:[{seq, turn, kind, data, at}], nextSeq, lastSeq, status, turn, done}`，下一次用 `nextSeq` 作 `afterSeq`；`done` 为 `true` 表示该轮已结束且事件已读完。
- 服务器推送（SSE）：`GET /v1/delegate/events?taskId=<dg_…>&after=<seq>`，请求按普通 `GET` 签名（需在 `--tasks` 开启 `delegate.events`）。每帧 `event: delegate`、`id: <nextSeq>`，`data` 是一份签名应答 `{payload, timestamp, signature}`（方法 `RESPONSE`、路径为请求的完整路径，`payload.result` 与 `delegate.events` 同形），空闲时每 15 秒发一行 `: ping`；该轮结束并推完后发 `event: end`（`{"reason":"done"}`），单次订阅最长 10 分钟（`{"reason":"timeout"}`），手机带上最后的 `id` 重连即可。经过反向代理时关闭缓冲（已带 `X-Accel-Buffering: no`）。

**Git Worktree 隔离**：`delegate.start` 带 `isolation: "worktree"` 与 `repoPath`（仓库根目录，必须在 `--allowed-roots` 内），可选 `baseRef`（默认 `HEAD`）、`branch`（默认 `haipro/<taskId>`）、`cleanupOnFinish`（默认 `true`）：

```bash
adb shell content call --uri $URI --method delegate/start \
  --arg '{"title":"修复不稳定的测试","prompt":"<任务描述>","backend":"native","provider":"claude","isolation":"worktree","repoPath":"/Users/<你>/src/<仓库>","baseRef":"main"}'
```

- 桥接服务在 `--delegate-worktrees-root`（默认 `<--state-dir>/delegate-worktrees`，`0700`）下创建 `<仓库名>-<路径哈希>/<taskId>`，用 `git worktree add -b <branch> -- <路径> <baseRef 解析出的提交>` 切出新分支，Agent 只在这个目录里干活，主工作树和其他 worktree 不受影响。`git worktree add` 在后台进行，这段时间任务显示为 `queued`。
- 启动前同步校验（失败立即返回错误码，什么都不会创建）：`repoPath` 必须是绝对路径、不含 `..`、解析符号链接后在白名单内（`REPO_PATH_INVALID` / `CWD_NOT_ALLOWED`），且就是 git 仓库的顶层目录（`REPO_INVALID` / `REPO_NOT_TOPLEVEL`）；`baseRef` 不能以 `-` 开头、不能是范围，必须解析为提交（`WORKTREE_BASE_INVALID`）；`branch` 要通过 `git check-ref-format --branch` 且不存在（`WORKTREE_BRANCH_INVALID` / `WORKTREE_BRANCH_EXISTS`，绝不接管已有分支）；`isolation: "worktree"` 只能配 `native`（`DELEGATE_ISOLATION_UNSUPPORTED`），不能同时传 `cwd`。git 的报错只以固定错误码回传。
- 自动回收（`cleanupOnFinish: true`）：取消后，或结束（完成或失败）且没有任何未提交、未跟踪的改动时，执行 `git worktree remove --force` 删除目录；分支保留（里面的提交不会丢）。有未提交改动时保留（`worktree.state: "kept"`），桥接服务重启遗留的也保留。`cleanupOnFinish: false` 始终保留。
- 下一轮 `delegate.send` 会在**同一路径**从该分支重新挂回 worktree（Claude 等按目录保存会话，路径不变才能续聊）。
- `delegate.cleanup {taskId, deleteBranch?}`：立即删除该任务的 worktree（即使有未提交改动）；`deleteBranch: true` 只在分支仍指向创建时的基准提交（没有任何新提交）时删除分支，否则返回 `branchKept: "HAS_COMMITS"`。删除分支后不能再续聊（`DELEGATE_WORKTREE_DELETED`）。
- 删除前逐项核对：路径必须正好是 `<worktrees-root>/<仓库目录>/<taskId>` 这一层级、不是符号链接、不是仓库自身的工作树、`.git` 是文件（linked worktree），并且出现在该仓库的 `git worktree list` 里，否则拒绝（`WORKTREE_PATH_INVALID` / `WORKTREE_NOT_LINKED` / `WORKTREE_NOT_REGISTERED`）。

`delegate.status` / `delegate.list` 对原生任务多返回 `turn`、`stream`、`providerSessionId`、`lastEventSeq`、`isolation` 和 `worktree {path, branch, state}`；`/health` 的 `delegate.native` 列出可用的流式运行器、可续聊的运行器以及是否启用了 worktree。启动时在 `--tasks` 里加上需要的 `delegate.send,delegate.events,delegate.cleanup`。

### 1d. 能力目录与 provider 健康（`capabilities.list`）

在 `--tasks` 里加上 `capabilities.list`，手机的 `delegate/capabilities` 就能零配置地选机器、选厂商和模型。它按厂商族（`claude` / `codex` / `gemini`，`agy` 归入 `gemini`）汇总：

- 每个运行器：命令是否存在且可执行（`binary`，只报命令名 `command`，**从不返回所在目录**）、可用引擎（`native` / `cli`）、`stream`、能否续聊（`resume`）、`models` / `defaultModel`、是否接受模型参数、`efforts`（有 `effortArgv` 才列出）；T3 映射的厂商另带 `t3` 引擎和 T3 默认模型。
- 每个厂商：`status` 为 `ready` / `auth_expired` / `rate_limited` / `unavailable`，降级时附固定措辞的 `reason`、`errorCode`、`since`、`until` 与连续次数 `failures`；以及 `available`、`backends`、`defaultModel`、`models`、`efforts`。
- 节点：`isolation`（worktree 可用时含 `worktree`，需要配置了 worktree 根目录且找得到 git）、`multiTurn`、`events`、`maxRunning`（`0` = 不限并发）、`concurrency`（`unlimited` / `capped`）、`running`、`healthTtlSec`。

健康状态完全来自真实运行，只在内存里（重启后都回到 `ready`）：一次运行以 `auth`（未登录、登录过期、API key 无效、401/403）失败，该厂商标为 `auth_expired`；以 `rate_limit`（429、usage limit、quota）失败标为 `rate_limited`；标记 15 分钟后自动失效，同类失败会续期，**同一厂商下一次干净结束的运行立即恢复 `ready`**。网络抖动、超时、续聊会话丢失、上下文超限等只属于单次运行的错误，以及取消，都不改变健康状态。原因文本是固定的，从不转述 CLI 的原话（可能带出密钥、路径或提示词）。

运行器文件为发现新增三个可选字段：

```json
{"claude": {"argv": ["/usr/local/bin/claude", "-p"], "promptVia": "stdin",
  "defaultModel": "claude-opus-5-5", "models": ["claude-opus-5-5", "claude-fable-5-2"],
  "healthArgv": ["/usr/local/bin/claude", "auth", "status"]}}
```

`healthArgv` 是可选的登录检查命令（绝对路径、不经 shell、不能含占位符）：`capabilities.list` 至多每 5 分钟运行一次（`{"probe": true}` 立即运行），8 秒超时；退出码 0 清除 `auth_expired`，非 0 且输出被归为 `auth` 时标记 `auth_expired`，其他失败（命令不存在、超时、无法识别）不改变状态；它看不到限流，所以从不清除 `rate_limited`。输出只用于分类，随即丢弃。`/health` 另附精简摘要 `capabilities: {providers: {claude: "ready", …}, worktrees}`（不运行检查命令）。

原生任务运行中，`delegate.status` / `delegate.list` 多带 `lastProgress: {kind, text}`：当前这一轮最新一步的一行摘要（工具调用名加命令或文件、状态阶段、回复末尾 140 字），从不包含工具输出。

### 1e. 先问手机再动手（`acpPermission: "ask"`、`delegate.question` / `delegate.answer`，Fusion FM-6B）

默认不开：运行器仍按配置直接答复 ACP 的权限请求（`reject` 或 `allow`）。把某个 ACP 运行器改成 `"acpPermission": "ask"`，它在 Agent 请求权限时**不立即答复**，而是：

1. 把这次请求挂起，记一条 `status` 事件 `{phase: "permission", decision: "pending", askId, title, options, timeoutMs}`；
2. 在 `delegate.result` 的同一条签名事件通道里排一条 `topic: "delegate.question"`、`eventId: "dlq-<taskId>-<askId>"` 的事件，`data` 为 `{taskId, nodeId, turn, askId, kind: "permission", text, detail?, options:[{id, label, kind: "allow"|"reject"}], answerable: true, timeoutMs, askedAt, title}`。`text` 是 Agent 自己给的标题（截断，不改写），`detail` 是它的原始入参摘要；
3. 等手机的 `delegate.answer {taskId, askId, optionId}`，或者超时（默认 10 分钟）。超时按 `reject` 的同一规则答复（先 `reject_once`，没有再 `reject_always`，都没有则 `cancelled`），手机上的卡随之消失。

规则：

- 手机只会看到「一次性」的选项：`allow_once` 和 `reject_once`（没有时用 `reject_always`）；`allow_always` 从不提供给手机。Agent 的请求里没有 `allow_once` 时没什么可问，按 `reject` 直接答复。
- `delegate.answer` 幂等：同一个 `askId` 只有第一次生效，之后（任何选项）都返回第一次的答复和 `duplicate: true`。已超时返回 `409 ASK_EXPIRED`，那一轮已结束或被取消返回 `409 ASK_ENDED`，桥接服务没问过（包括重启之后）返回 `404 ASK_NOT_FOUND`。迟到的回答从不当成同意。
- 每次问题结束（手机答复、超时）再排一条 `eventId: "dlq-<taskId>-<askId>-done"` 的事件，`data` 为 `{taskId, nodeId, turn, askId, resolved: true, outcome: "answered"|"expired"|"resolved", optionId?}`；回合结束不另发，`delegate.result` 本身就说明它结束了。
- 同一回合可以连续或同时有多个请求，各有自己的 `askId`，按各自的 JSON-RPC ID 答复。
- 桥接服务重启：上次挂起的回合按 `BRIDGE_RESTARTED` 关闭并回收进程，什么都没有被批准。
- T3 后端：线程有待答请求（`pendingRequestCount > 0` 或 `waiting` / `needs_input` / `blocked`）时发一条 `kind: "t3"`、`answerable: false`、没有选项的问题（`text` 是线程最新的助手消息），T3 里答复后发 `outcome: "resolved"`。它只能在 T3 里回答，`delegate.answer` 返回 `409 ASK_NOT_ANSWERABLE`。
- 用 `ask` 的运行器必须同时在 `--tasks` 里开 `delegate.answer`（否则启动报 `DELEGATE_ANSWER_REQUIRED`），手机端该节点的 `tasks` 里也要列出 `delegate.answer`。`/health` 的 `delegate.asks` 列出用 `ask` 的运行器和当前挂起的问题数。

这是 Mac 侧的行为变化：改成 `ask` 后，那一轮会停下来等手机，最长到超时。改回 `reject` / `allow` 即恢复。

### 2. 每台 Mac：启动桥接服务

```bash
python3 flavors/haipro/bridge/haipro-node-bridge.py --node-id mac-mini \
  --secret-file ~/.haipro-bridge/mac-mini.key serve \
  --tasks echo,system.status,delegate.start,delegate.status,delegate.list,delegate.cancel \
  --labels always-on \
  --allowed-roots ~/src --allowed-roots ~/Documents/agent-work \
  --delegate-runners-file ~/.haipro-bridge/runners.json \
  --delegate-t3-file ~/.haipro-bridge/t3.json
```

MacBook Air 上同样启动，换成 `--node-id macbook-air --secret-file ~/.haipro-bridge/macbook-air.key --labels portable`。

- 每个 `delegate.*` 任务都要在 `--tasks` 里显式列出才开启；只开 `delegate.status` 不能启动任务。开启任何一个都必须至少给 `--delegate-runners-file` 或 `--delegate-t3-file` 之一；给了运行器文件就必须同时给 `--allowed-roots`，否则拒绝启动。只配 T3 时可以不给白名单，但此时手机不能指定 `cwd`，一律用 `defaultProjectId`。
- `--allowed-roots`：工作目录白名单（可重复，或用 `:` 分隔）。`cwd` 解析符号链接后必须落在其中某个目录内，否则返回 `403 CWD_NOT_ALLOWED`；不传 `cwd` 时用第一个根目录。不允许把 `/` 当白名单。
- 委派任务（CLI 子进程、T3 线程与原生运行合计）默认**不限并发**：`--delegate-max-running` 默认 `0`，桥接层绝不因槽位满返回 `429 BUSY`，多个 Bot 可同时向同一台 Mac 委派。只有本机主人显式传 `--delegate-max-running N`（N>0）时才启用可选上限，满 N 个后新的 `delegate.start` / `delegate.send` / `adopt` 返回 `429 BUSY`（任务 ID 不被消耗，可稍后重试）。`capabilities.list` 的 `maxRunning` 为 `0` 且 `concurrency:"unlimited"` 表示不限；设了上限时为 N 且 `concurrency:"capped"`。
- 所有运行记录持久化在 `<--state-dir>/delegate.sqlite3`（表 `delegated_tasks`：状态 `running`/`completed`/`failed`/`cancelled`、厂商、模型、强度、引擎、T3 线程 ID、摘要、输出尾段、退出码、耗时，文件 `0600`；旧版数据库启动时自动补列），完整输出在 `<--state-dir>/delegate-logs/<taskId>.log`（`0600`，只留在本机）。保留最近 500 条已结束的记录。
- 桥接服务重启时，仍标为 `running` 的旧记录无法再跟踪，会被关闭为 `failed`（摘要以 `BRIDGE_RESTARTED` 开头）并照常回报手机。

### 3. 协议

`delegate.*` 走同一个签名派发入口 `POST /v1/tasks/dispatch`（native 的事件另有 SSE 订阅），但**同步应答**：返回 `200` 和 `result`（`{payload, timestamp, signature}`），签名方法为 `RESPONSE`、路径为 `/v1/tasks/dispatch`，`payload` 内含 `requestId`（本次派发的 `rt_…`）、`node`、`task` 和 `result`，手机逐项校验，中继无法伪造或重放。这些任务不产生回执。

| 任务 | 输入 | 结果 |
| --- | --- | --- |
| `delegate.start` | `{taskId?, title, prompt, runner?, provider?, model?, effort?, backend?, cwd?, timeoutSec?}`（`taskId` 形如 `dg_<hex>`，同一 ID 重发返回原记录 + `duplicate`；只传 `runner` 的旧调用行为不变） | `{taskId, status:"running"|"queued", nodeId, provider, model, effort, backend, remoteThreadId, runner, cwd, startedAt, ...}`，立即返回，子进程或 T3 线程在后台运行 |
| `delegate.status` | `{taskId}` | 状态（`queued`/`running`/终态）、厂商/模型/引擎/`remoteThreadId`、耗时、摘要、`outputTail`（CLI 运行中实时读取最近 1000 字符；T3 为最新助手消息） |
| `delegate.list` | `{status?, limit?≤50}` | `{nodeId, tasks, running}`（不含输出；`running` 含排队中） |
| `delegate.cancel` | `{taskId}` | CLI：对整个进程组先 `SIGTERM`、3 秒后 `SIGKILL`；T3：中断该线程（见 1b）；native：连同脱离进程组的子孙一起回收（见 1c）。状态记为 `cancelled`；已结束的返回 `alreadyFinished` |
| `delegate.send` | `{taskId, prompt, turn?, timeoutSec?}`（仅 native） | 下一轮已开始：`{turn, status:"queued", providerSessionId, ...}`；上一轮未结束 `409 DELEGATE_BUSY`，没有会话 `409 DELEGATE_NO_SESSION` |
| `delegate.events` | `{taskId, afterSeq?, limit?≤200, waitMs?≤8000}`（仅 native） | `{events, nextSeq, lastSeq, status, turn, done}`；也可用 SSE 订阅（见 1c） |
| `delegate.cleanup` | `{taskId, deleteBranch?}`（仅 worktree 隔离的任务） | 回收结果 `cleanup: {worktree, branchDeleted, branchKept?}` 与最新任务状态 |
| `capabilities.list` | `{probe?}` | 能力目录（`schema: "haipro.capabilities/1"`），见 1d |
| `delegate.answer` | `{taskId, askId, optionId}`（仅 `ask` 运行器挂起的权限请求） | `{taskId, askId, optionId, decision: "allowed"|"rejected", state: "answered", duplicate}`；已超时 / 已结束 / 不存在 / 只能在 T3 回答分别为 `409 ASK_EXPIRED` / `409 ASK_ENDED` / `404 ASK_NOT_FOUND` / `409 ASK_NOT_ANSWERABLE`，见 1e |

任务结束（`completed` / `failed` / `cancelled`，含超时）时写入一条事件：`topic: "delegate.result"`、`eventId: "dlg-<taskId>-<status>"`（原生任务第 N 轮（N > 1）为 `dlg-<taskId>-t<N>-<status>`，`data` 另含 `turn`、`canContinue`、`lastEventSeq` 等；手机按事件 ID 只唤醒主会话一次，旧轮次迟到的结果不会关闭新一轮），`data` 含 `taskId`、`nodeId`、`title`、`status`、`summary`（输出最后几行或 T3 最新助手消息）、`elapsedMs`、`runner`、`provider`、`model`、`effort`、`backend`、`remoteThreadId`、`startedAt`、`finishedAt`、`exitCode`、`timedOut`、`labels`。手机用已有的 `remote/events/poll` 拉取（建议节点配 `pollSeconds`），事件同样逐条签名。

### 4. 手机端配置

两台 Mac 各自一条节点（各自的密钥），`labels` 用于挑选机器，`delegateDefaultNode` 指定默认派给谁：

```json
{
  "schema": "haipro.remote-nodes/1",
  "delegateDefaultNode": "mac-mini",
  "nodes": [
    {"id": "mac-mini", "label": "Mac mini", "labels": ["always-on"], "transport": "connect", "controlPlaneUrl": "https://connect.example.org",
     "machineId": "mac-mini", "accountTokenFile": "/data/local/agentos/runtime/haipro/secrets/connect-account.token", "pollSeconds": 60,
     "tasks": ["echo", "system.status", "delegate.start", "delegate.status", "delegate.list", "delegate.cancel",
               "delegate.send", "delegate.events", "delegate.cleanup", "capabilities.list"],
     "secretFile": "/data/local/agentos/runtime/haipro/secrets/mac-mini.key"},
    {"id": "macbook-air", "label": "MacBook Air", "labels": ["portable"], "transport": "connect", "controlPlaneUrl": "https://connect.example.org",
     "machineId": "macbook-air", "accountTokenFile": "/data/local/agentos/runtime/haipro/secrets/connect-account.token", "pollSeconds": 60,
     "tasks": ["delegate.start", "delegate.status", "delegate.list", "delegate.cancel"],
     "secretFile": "/data/local/agentos/runtime/haipro/secrets/macbook-air.key"}
  ]
}
```

手机端调用（`taku.root` 范围，与 `remote/*` 相同）：

```bash
URI=content://org.agentos.assistant.open-access
adb shell content call --uri $URI --method delegate/nodes
adb shell content call --uri $URI --method delegate/start \
  --arg '{"title":"修复不稳定的测试","prompt":"在 app 仓库里找出并修复 flaky 测试，跑全量测试","runner":"claude","cwd":"/Users/<你>/src/app","notifyThreadId":"<单聊会话ID>"}'
adb shell content call --uri $URI --method delegate/start \
  --arg '{"title":"重做设置页视觉","prompt":"……自包含的需求……","provider":"claude","model":"<Claude 模型 ID>","effort":"max","backend":"auto","nodeId":"mac-mini","workspace":"/Users/<你>/src/app","notifyThreadId":"<单聊会话ID>"}'
adb shell content call --uri $URI --method delegate/status --arg '{"taskId":"dg_..."}'
adb shell content call --uri $URI --method delegate/list --arg '{"status":"running"}'
adb shell content call --uri $URI --method delegate/cancel --arg '{"taskId":"dg_..."}'
# 多轮原生任务与能力目录（节点的 tasks 里需列出 delegate.send / delegate.events / delegate.cleanup / capabilities.list）
adb shell content call --uri $URI --method delegate/capabilities
adb shell content call --uri $URI --method delegate/send --arg '{"taskId":"dg_...","prompt":"继续：补上边界用例的测试","requestId":"req-0001-turn2"}'
adb shell content call --uri $URI --method delegate/events --arg '{"taskId":"dg_...","afterSeq":0,"waitMs":5000}'
adb shell content call --uri $URI --method delegate/cleanup --arg '{"taskId":"dg_...","deleteBranch":true}'
```

手机端每条记录、`delegate/status` 的 `card`、`delegate/cancel` 的 `card` 和 `remote_delegate` 事件都带同一组任务卡字段：`taskId`、`title`、`nodeId`、`nodeLabel`、`provider`、`model`、`effort`、`backend`、`remoteThreadId`、`status`（`queued` | `running` | `completed` | `failed` | `cancelled`）、`startedAtMs`、`finishedAtMs`、`summary`。手机端在 `provider`、`model`、`effort`、`backend` 只发调用方真正给出的字段，所以只传 `runner` 的旧调用能原样发给旧版桥接服务；旧记录读出时按 `runner` / `model` 推断厂商、`backend` 记为 `cli`。聊天里的派活回复下方会据此渲染一张紧凑的委派任务卡（厂商徽标、模型名、目标机器、`T3` 标记、实时计时与停止），卡片通过 Agent 网关的 `delegates` 操作（`list` / `status` / `cancel`，不能 `start`）读取与停止。

结果如何回到单聊：任务结束的 `delegate.result` 被验签后，手机只关闭一次本地记录（重复事件、状态刷新看到的同一结局、重放都不会再通知），并在一方事件来源 `remote_delegate`（匹配键 = 节点 ID）上发布一条精炼通知（如 `Mac mini finished “修复不稳定的测试” after 3m 5s`）。`delegate/start` 带了 `notifyThreadId` 时，手机替该会话挂一个一次性的 `remote_delegate` 等待（与 Agent 自己的 `events/wait` 相同的机制和每日唤醒额度），结果到达即自动唤醒单聊；还有其他任务在跑时会重新挂上。两个结果在同一次拉取中先后到达时，第二个会在下一次后台拉取周期补投，每个结果只送达一次。想让所有 Mac 结果都进入某个会话，也可以在用户界面为它绑定 `remote_delegate`（`matchKey` 用 `*`）。

## 跨端查阅与调度会话（`sessions.list` / `sessions.read` / `sessions.send` / `sessions.stop`）

手机单聊里的 Agent 是所有会话的总控：可以按关键词找到你在这台 Mac 上其他工具里的会话（例如本地协作会话 CLI、IDE/工作台线程 CLI），读最近几条消息拿来对照作答；你另外开启写任务并登记对应命令后，还能给这些会话发一条消息让它继续干活（`sessions.send`）或叫停正在跑的一轮（`sessions.stop`）。桥接服务只运行你在本机配置文件里登记的命令。手机本机的会话不需要 Mac：`sessions/list`、`read`、`create`、`send`、`stop`、`rename`、`archive`、`unarchive`、`delete` 直接用 `scope:"local"`（护栏：不能归档/删除主单聊或正在运行的会话，主单聊运行中不能给自己发消息或叫停自己，每个会话最多 3 条未开始的消息，10 分钟滚动限额防止会话互相驱动）。

### 1. 会话来源文件（只放在本机，权限必须 `0600`，不要提交到仓库）

`~/.haipro-bridge/session-providers.json`：

```json
{
  "schema": "haipro.session-providers/1",
  "providers": {
    "codex": {
      "listArgv": ["/absolute/path/to/session-cli", "list", "--json", "--limit", "{limit}"],
      "listQueryArgv": ["--search", "{query}"],
      "readArgv": ["/absolute/path/to/session-cli", "show", "{sessionId}", "--json", "--limit", "{limit}"],
      "readBeforeArgv": ["--before", "{beforeSeq}"],
      "sendArgv": ["/absolute/path/to/session-cli", "send", "{sessionId}"],
      "stopArgv": ["/absolute/path/to/session-cli", "stop", "{sessionId}"],
      "timeoutSec": 8, "searchesContent": false, "description": "local coding sessions"
    },
    "workbench": {"enabled": false, "listArgv": ["/absolute/path/to/other-cli", "threads"], "readArgv": ["/absolute/path/to/other-cli", "thread", "{sessionId}"]}
  }
}
```

- 来源名形如 `[a-z][a-z0-9_.-]*`（`phone` 保留给手机本机）。`listArgv[0]`、`readArgv[0]` 必须是绝对路径，不经过 shell；文件组或其他用户有任何权限都会拒绝启动（`SESSION_PROVIDERS_PERMISSIONS`）。
- 占位符白名单：`{limit}`；`{query}` 只能出现在 `listQueryArgv`（手机带了关键词才追加）；`{sessionId}` 必须出现在 `readArgv`；`{beforeSeq}` 只能出现在 `readBeforeArgv`（向前翻页时才追加）。每个值只替换进一个 argv 元素、只替换一次。
- 防参数注入：关键词不能以 `-` 开头、不能含控制字符（≤ 200 字符）；`sessionId` 必须匹配 `[A-Za-z0-9][A-Za-z0-9_.:@-]{0,127}`；`limit` 1–50，`beforeSeq` ≥ 1，`maxCharsPerMessage` ≥ 0（不传或 0 = 不截断），`maxResponseBytes` ≥ 1。不合规返回 `400 INPUT_INVALID`，命令不会运行。
- 命令约定：退出码 `0` 并在标准输出打印 JSON；退出码 `4` 表示会话不存在（`404 SESSION_NOT_FOUND`），其他非零为 `502 PROVIDER_FAILED`，超时（1–9 秒，默认 8；手机最多等 10 秒）整组杀掉并返回 `504 PROVIDER_TIMEOUT`，不是 JSON 返回 `502 PROVIDER_OUTPUT_INVALID`。
  - 列表：`{"sessions":[{"sessionId","title","updatedAt"(秒或毫秒),"preview"?,"archived"?}]}`（也接受顶层数组、`id` 代替 `sessionId`）。桥接服务按标题/预览做关键词过滤（全部词都要命中，不区分大小写）；`"searchesContent": true` 表示该命令自己会搜内容，它返回的行都保留（标 `match:"content"`）。`archived:true` 的行只有手机传 `includeArchived` 才返回。
  - 读取：`{"title"?, "messages":[{"seq","role","text","at"?}], "hasMore"?}`，`seq` 从 1 递增。桥接服务会丢掉 `seq` 无效的消息，把未知角色归为 `other`。**默认原样返回每条完整消息**，只有手机显式传正整数 `maxCharsPerMessage` 时才按它截断（任意大小，带 `truncated:true` 和原长 `chars`）。
  - 应答大小：手机在请求里带 `maxResponseBytes` 声明它能读的签名应答大小（当前手机为 6 MiB），桥接服务最多按 6 MiB（`SESSION_READ_WIRE_BYTES`，按 JSON 转义后的字节计，中文约 6 字节/字）装页；放不下的旧消息留到下一页（`hasMore`），从不截断。只有**单条消息本身就超过整份应答**（数 MiB 级，防内存炸弹的底线）才会被截到放得下并标 `truncated:true`。
  - 兼容：没带 `maxResponseBytes` 的旧手机只能读 64 KiB，桥接服务对它仍按 56,000 字节装页；新手机遇到不认识 `maxResponseBytes` 的旧桥接服务（`INPUT_INVALID`）会自动用旧格式（`maxCharsPerMessage` ≤ 8000）重问一次，并把旧桥接服务的 `truncated`/`chars` 如实透传。
  - 端到端上限：Mac 应答 ≤ 6 MiB → Connect 中继按流转发、不设应答上限 → 手机 `RemoteNodeBridge` 最多读 8 MiB（超出报 `REMOTE_RESPONSE_TOO_LARGE`，不再静默截断）→ 手机 `sessions/read` 一页消息 ≤ 4,000,000 字节（UTF-8 JSON，余下留给下一页）→ App 本地 socket 6,000,000 字节 → open-access（> 256 KiB 走 `resultUri`，≤ 8 MiB）/ AgentGateway（≤ 8 MiB）。
- 写命令（可选，缺省即该来源只读）：`sendArgv`、`stopArgv` 的 `argv[0]` 必须是绝对路径，`{sessionId}` 必填且是唯一允许的占位符（消息正文没有占位符，不会进入 argv）。
  - `sessions.send`：输入 `{"provider","sessionId","text"}`，`text` 非空、≤ 16,000 字符、不含 NUL，**原样写入命令的标准输入**；命令应把它作为一条新消息发给该会话并在超时内返回（让会话在后台跑，不要等它答完）。退出码 `0` 即成功，标准输出可为空，也可打印 `{"accepted":false}`（被拒）或 `{"turnId":"..."}`；退出码 `4` 为 `SESSION_NOT_FOUND`。
  - `sessions.stop`：输入 `{"provider","sessionId"}`；命令中断该会话正在运行的一轮。标准输出可为空，`{"stopped":false}` 表示没有可停的。
  - 给未配置写命令的来源发 `send`/`stop` 返回 `403 PROVIDER_READ_ONLY`，命令不会运行。
- 子进程的环境去掉所有 `HAIPRO_*` 变量，工作目录是你的主目录；读命令的标准输入为空，只有 `sendArgv` 从标准输入收到消息正文。列表/读取请只登记只读子命令。

### 2. 启动与手机端配置

```bash
python3 flavors/haipro/bridge/haipro-node-bridge.py --node-id mac-mini \
  --secret-file ~/.haipro-bridge/mac-mini.key serve \
  --tasks echo,system.status,sessions.list,sessions.read,sessions.send,sessions.stop \
  --session-providers-file ~/.haipro-bridge/session-providers.json
```

每个任务都要在 `--tasks` 里显式开启，开启任一个都必须给出有效的 `--session-providers-file`（否则 `SESSION_PROVIDERS_REQUIRED`，拒绝启动）；开启 `sessions.send` / `sessions.stop` 时至少一个来源要配置 `sendArgv` / `stopArgv`（否则 `SESSION_WRITE_PROVIDERS_REQUIRED:sendArgv` / `:stopArgv`，拒绝启动）。`/health` 只返回来源名（`sessionProviders`，开启写任务时另有 `sessionWriters`），不返回命令或路径。与 `delegate.*` 一样同步应答：签名方法 `RESPONSE`、路径 `/v1/tasks/dispatch`，`payload` 绑定本次请求的 `requestId`、`node`、`task`。

手机端在该节点的 `tasks` 里加上 `"sessions.list", "sessions.read"`（要调度再加 `"sessions.send", "sessions.stop"`）。手机调用（`taku.root` 范围）：

```bash
adb shell content call --uri $URI --method sessions/list --arg '{"scope":"all","query":"trip"}'
adb shell content call --uri $URI --method sessions/read --arg '{"scope":"local","sessionId":"<会话ID>","limit":20}'
adb shell content call --uri $URI --method sessions/read --arg '{"scope":"remote","nodeId":"mac-mini","provider":"codex","sessionId":"<会话ID>"}'
adb shell content call --uri $URI --method sessions/send --arg '{"scope":"remote","nodeId":"mac-mini","provider":"codex","sessionId":"<会话ID>","text":"把测试再跑一遍"}'
adb shell content call --uri $URI --method sessions/stop --arg '{"scope":"remote","provider":"codex","sessionId":"<会话ID>"}'
adb shell content call --uri $URI --method sessions/create --arg '{"title":"调研","prompt":"调研三家酒店的价格"}'
adb shell content call --uri $URI --method sessions/send --arg '{"sessionId":"<本机会话ID>","text":"再对比一下火车"}'
```

`scope:"remote"` 不带 `nodeId` 时，列表会询问所有开启了 `sessions.list` 的 Mac（某台连不上只记在 `errors`，不影响其他结果），读取、发送、叫停则用 `delegateDefaultNode`（若它开启了对应任务），否则用第一台开启的 Mac。

## 全源会话扫描与续聊接管（`--session-sources`、`delegate.adopt`）

不想为每个工具写会话命令时，桥接服务自带三个**只读**扫描器（`haipro_session_sources.py`，与本脚本放在同一目录）：

| 来源 | 读什么（默认路径，可用参数改） | 怎么读 |
| --- | --- | --- |
| `claude` | Claude Code 项目对话 `~/.claude/projects/<项目>/<sessionId>.jsonl`（`--claude-projects-dir`） | 只取 user / assistant 正文、工作目录和标题行；工具调用与输出、侧链、环境上下文块都不要；该目录下别的文件一概不打开，绝不碰凭据 |
| `codex` | Codex 会话 `~/.codex/sessions/YYYY/MM/DD/rollout-*-<sessionId>.jsonl`（`--codex-sessions-dir`） | 只取 `session_meta`（ID、目录）与 user / assistant 消息；developer 指令、`AGENTS.md` 注入、工具调用都不要 |
| `t3` | T3 Code 状态库 `~/.t3/userdata/statev2.sqlite`（`--t3-state-db`） | `file:…?mode=ro` + `PRAGMA query_only` 只读打开，查线程与消息投影表（v2 编排表或旧版 `projection_*` 表），不写任何东西 |

列表只读每个文件开头与结尾各 256 KiB（按 mtime 最新优先，最多看 600 个文件，按 `(mtime, size)` 缓存）；读取整段对话时逐行解析，超长的行（巨型工具输出）直接跳过。

```bash
python3 flavors/haipro/bridge/haipro-node-bridge.py --node-id mac-mini \
  --secret-file ~/.haipro-bridge/mac-mini.key serve \
  --tasks echo,system.status,sessions.list,sessions.read,delegate.start,delegate.status,delegate.list,delegate.cancel,delegate.send,delegate.events,delegate.adopt \
  --session-sources claude,codex,t3 --node-label "Mac mini" \
  --delegate-runners-file ~/.haipro-bridge/delegate-runners.json --allowed-roots ~/work
```

- 只给 `--session-sources` 就能开 `sessions.list` / `sessions.read`；同时给 `--session-providers-file` 时两者合并，名字不能重复（`SESSION_SOURCE_CONFLICT:<名字>`，拒绝启动）。内置来源一律只读：对它们 `sessions.send` / `sessions.stop` 返回 `403 PROVIDER_READ_ONLY`。
- `delegate.adopt` 要在 `--tasks` 里**单独**加上（`DELEGATE_TASKS` 不含它，开全部 `delegate.*` 的旧配置行为不变），并且必须同时给 `--session-sources`（否则 `ADOPT_SOURCES_REQUIRED`，拒绝启动）。`/health` 多一个 `adoptSources`（只有名字）。

### 1. `sessions.list` / `sessions.read` 新字段（向下兼容：旧字段一个不少）

每一行（以及 `sessions.read` 的应答头）多出：

| 字段 | 含义 |
| --- | --- |
| `originSource` | `"t3"` / `"codex"` / `"claude"`；已经是本机 HaiPro 原生任务的为 `"haipro"`；登记命令的来源为其名字 |
| `adopted` | 是否已转成 HaiPro 原生任务 |
| `adoptedTaskId` | 转成的原生任务 `dg_…`，未转化为 `null` |
| `updatedAtMs`、`cwd`、`nodeId`、`nodeLabel` | 毫秒更新时间（已接管的取原会话与原生任务较新者）、原工作目录、本机 ID 与名字（`--node-label`） |
| `mirrorOf`（偶有） | 该 Codex / Claude 会话其实是某个 T3 线程的底层会话（`{"source":"t3","sessionId":…}`） |

列表自动去重折叠：同时列 T3 时，作为 T3 线程底层的 Codex / Claude 会话不再单独出现；本机原生任务让 Claude Code / Codex 自己写下的会话记录显示为 `originSource:"haipro"`（指向那个任务），若该任务就是某个外部会话接管来的则直接隐藏，由原会话那一行（`adopted:true`）代表。

`sessions.read` 接受 `source`（与 `provider` 同义，两者都给必须一致）+ `sessionId`，返回标准化消息 `{seq, role:"user"|"assistant", text, timestampMs, at, chars}`，翻页与字节上限同上。`source:"haipro"` + 原生任务 ID 读取**接管后的完整对话**：导入的历史，然后每一轮你发的消息和 Agent 的回答（另带 `importedFrom {source, sessionId}`）。

### 2. `delegate.adopt`：续聊即收编

输入：`{"source":"t3"|"codex"|"claude", "sourceSessionId", "prompt", "provider"?, "model"?, "effort"?, "title"?, "isolation"?:"shared"|"worktree", "cwd"?, "timeoutSec"?, "runner"?, "taskId"?, "baseRef"?, "branch"?, "cleanupOnFinish"?}`。

1. 用只读扫描器取回该会话的完整历史和原工作目录（`cwd` 可覆盖；必须落在 `--allowed-roots` 内，否则 `403 CWD_NOT_ALLOWED`；`isolation:"worktree"` 时以它为仓库新建隔离 worktree）。
2. 在 `native` 引擎里**新建**一条 HaiPro 原生任务：首轮输入是 `<imported_conversation …>` 上下文块（最近的消息原文，每条 ≤ 6,000 字、合计 ≤ 60,000 字；放不下的更早轮次折成「你之前的要求」摘要，第一条要求一定保留）+ `<new_message>` 里你的新消息。默认沿用原会话的厂商（`claude` / `codex`，T3 按线程的厂商），本机没有该厂商的流式运行器时退回第一个可用的；显式给的 `provider` 不会退回。**不调 T3，不 resume、也不写原 Codex / Claude 会话。**
3. 在 `delegate.sqlite3` 里记下 `adopted_sessions`（`source + sourceSessionId → taskId`，一个会话只接管一次）和 `session_messages`（导入的历史 + 每轮你的消息）。之后用 `delegate.send` 继续聊（只发新消息，原生会话自己记得上下文），`delegate.events` / `delegate.result` 与普通原生任务完全一样。

应答：原生任务视图（`taskId`、`backend:"native"`、`turn`、`cwd`…）加 `adopted:true`、`originSource`、`sourceSessionId`、`status:"running"`、`importedMessages`、`contextMessages`、`digestedMessages`、`contextTruncated` 和一张 `card`。同一会话再次 `adopt` 不会新开任务，返回已有任务并带 `alreadyAdopted:true`（同一 `taskId` 重试另带 `duplicate:true`）。错误码：`ADOPT_SOURCE_NOT_ENABLED`、`SESSION_NOT_FOUND`、`ADOPT_CWD_UNKNOWN`、`CWD_NOT_ALLOWED`、`DELEGATE_ID_IN_USE`、`RUNNER_NOT_ALLOWED`、`BUSY` 等。

手机端在节点 `tasks` 里加上 `"delegate.adopt"`，调用 `delegate/adopt`（`taku.root`）：

```bash
adb shell content call --uri $URI --method sessions/list --arg '{"scope":"remote","nodeId":"mac-mini","source":"claude"}'
adb shell content call --uri $URI --method delegate/adopt --arg '{"nodeId":"mac-mini","source":"claude","sourceSessionId":"<会话ID>","prompt":"顺便补一个回归测试"}'
adb shell content call --uri $URI --method sessions/read --arg '{"scope":"remote","nodeId":"mac-mini","source":"haipro","sessionId":"dg_…"}'
```

## 统一屏幕工作台：Mac 屏幕（`screen.*`）

手机的 Unified Screen Hub 用同一套 `screen/*` 协议操作「手机后台屏」（`local:bg`）和开启了 `screen.*` 的 Mac（`remote:<节点ID>`）。Mac 默认直接调用 `screencapture` 截主屏，System Events 读取前台应用的辅助功能 UI 树，CoreGraphics 处理点击、输入、按键和滚轮。也可以让独立的 Taku Connect.app 负责这些操作。两种模式都保留原桥的签名、任务白名单、坐标校验、`open` 启动应用及 `sips` 压缩逻辑，单次签名应答仍限制在 64 KiB 内。

### 1. 启用

```bash
python3 flavors/haipro/bridge/haipro-node-bridge.py --node-id mac-mini \
  --secret-file ~/.haipro-bridge/mac-mini.key serve \
  --tasks echo,system.status,screen.info,screen.screenshot,screen.snapshot,screen.click,screen.type,screen.press,screen.scroll,screen.launch
```

- 每个任务都要在 `--tasks` 里显式开启；只想「看」就只开 `screen.info,screen.screenshot`。`screen.info` 只报告已开启的操作。
- 在「系统设置 → 隐私与安全性」给实际执行操作的程序授予屏幕录制（截图）和辅助功能（UI 树与输入）权限。默认模式下是运行桥接服务的程序，独立模式下是 Taku Connect.app。缺权限时调用返回 `SCREEN_PERMISSION_REQUIRED`。
- 坐标：归一化 `x`,`y`（0..1，默认），或 `space:"screen"` 的整数点坐标（`screen.info` 的 `width`/`height`，单位为点，不是像素）。输入校验与手机端相同：`text` ≤ 2000 且不含控制字符，`key` 取白名单（字母/数字必须带 `modifiers`），`app` 不能以 `-` 开头、不能含 `/` 或 `..`。同一时间只执行一个屏幕操作。

#### 可选的 Taku Connect.app 屏幕后端

把 `taku_connect_screen.py` 和 `haipro-node-bridge.py` 放在同一个目录。在启动桥之前执行以下命令。使用 LaunchAgent 时，在该任务的 `EnvironmentVariables` 中填入展开后的绝对路径，再重新加载任务。无需调整手机配对或桥接端口。

```bash
export TAKU_CONNECT_HOST_SOCKET="$HOME/.local/share/taku-connect-host/host.sock"
"/Applications/Taku Connect.app/Contents/MacOS/taku-connect-host" ctl health
"/Applications/Taku Connect.app/Contents/MacOS/taku-connect-host" ctl screen '{"action":"info"}'
```

桥通过同一用户的私有 Unix 套接字向 `/v1/screen/action` 发送 JSON。套接字与所在目录应分别设为 `0600`、`0700`。主屏取索引 0 的主显示器，坐标以点为单位。截图需要 Host 支持 `screenshot` 返回 PNG，UI 树需要 `snapshot`。仅 `info` 成功无法验证这两项或输入权限。

套接字缺失、对端用户不符或连接失败时返回 `SCREEN_HOST_UNAVAILABLE`。超时返回 `SCREEN_TIMEOUT`，响应损坏时可能返回 `SCREEN_HOST_INVALID_REPLY`。操作没有收到有效回执时不要直接重发，先检查界面结果。桥不会自动重试或切回本地输入。若需切回原后端，清除该环境变量并重启桥，保留原先所需的系统权限。Android 屏幕分支不读取这项配置。

### 2. 手机端配置与调用

在 `remote-nodes.json` 该节点的 `tasks` 里列出要允许的同名任务（手机端白名单与 Mac 端 `--tasks` 取交集）。手机调用（`taku.root` 范围）：

```bash
adb shell content call --uri $URI --method screen/list --arg '{}'
adb shell content call --uri $URI --method screen/screenshot --arg '{"target":"remote:mac-mini","maxWidth":1024}'
adb shell content call --uri $URI --method screen/click --arg '{"target":"remote:mac-mini","x":0.42,"y":0.18}'
adb shell content call --uri $URI --method screen/type --arg '{"target":"remote:mac-mini","text":"hello"}'
adb shell content call --uri $URI --method screen/press --arg '{"target":"remote:mac-mini","key":"enter"}'
```

`screen/list` 并行询问所有开启了 `screen.info` 的 Mac（6 秒总时限），连不上或超时的 Mac 标为 `online:false` 并保留上次的分辨率，不影响手机后台屏条目。Agent 应用的「后台工作区」页顶部会出现屏幕切换胶囊，可直接查看与操作 Mac 画面。

## 测试

```bash
python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'   # 含本桥接服务的单元、事件队列、模板执行器、多 Mac 委派（含 T3 Server JSON-RPC 模拟服务与模拟 t3 命令、CLI 兜底、无 shell 注入）、会话查阅/调度（真子进程）、屏幕驱动（模拟后端）与 HTTP 端到端测试
bash system/assistant/test-haipro-host.sh                             # 手机端 Broker 主机测试（含 Connect/DPoP、共享 HMAC 向量、sessions/* 与 screen/*）
```
