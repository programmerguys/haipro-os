# HaiPro 远端节点桥接服务（`haipro-node-bridge.py`）

HaiPro OS Phase 2 让手机上的 Broker 把小型异步任务派发到你自己的另一台机器（Mac mini 或任意 Linux 主机），并把执行回执、外部连接器事件签名后送回手机，进入现有的主动事件总线（去重、防抖、免打扰、Proposal 确认）。

本目录是**参考实现**：只用 Python 3 标准库，零第三方依赖，单文件即可部署。

| 端点 | 说明 |
| --- | --- |
| `GET /health` | 存活检查，返回节点 ID 与已启用任务名，不含任何密钥 |
| `POST /v1/tasks/dispatch` | 手机签名派发的任务。验签、防重放、任务白名单校验后立即返回 `202`，任务在后台执行 |
| `GET /v1/tasks/<taskId>` | 签名查询任务状态和结果（轮询用） |

## 安全边界

- **签名**：双向统一 HMAC-SHA256。签名原文为 `"v1\n" + 时间戳 + "\n" + 方法 + "\n" + 路径 + "\n" + sha256hex(body)`，请求头 `X-HaiPro-Timestamp`（Unix 秒）、`X-HaiPro-Signature: v1=<hex>`、`X-HaiPro-Node`（节点 ID）。时间窗 ±5 分钟，每个 `eventId` 只接受一次（去重记录保留时间长于时间窗，过窗的旧请求直接因时间戳被拒）。
- **任务白名单**：只有 `--tasks` 列出的任务会执行，全部只读：
  - `echo`：回显，用于联调；
  - `system.status`：系统、负载、磁盘余量；
  - `notes.search`：只在 `--notes-dir` 内搜索 `.md/.txt/.org`，跳过指向目录外的符号链接；
  - `command.run`：只能运行 `--commands-file` 里由你预先定义的绝对路径 argv，不经过 shell，调用方不能传参数，20 秒超时，输出截断。
- **密钥**：只从 `--secret-file`（必须是仅属主可读写，否则拒绝启动）或环境变量 `HAIPRO_NODE_SECRET` 读取，至少 32 个字符。程序不打印、不记录、不发送密钥；访问日志只记录方法和路径。
- **监听地址**默认 `localhost`。需要让手机访问时，放在 TLS 反向代理之后（手机端要求 `https://`），或使用你自己的私有组网，并在手机配置里把该主机名显式加入 `trustedHosts` 才允许 `http://`。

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

- `--deliver adb`：任务完成后通过 `adb shell content call ... --method remote/ingest` 把签名回执送回手机（需要该机器能 adb 连接手机）。
- `--deliver outbox`（默认）：回执写到 `~/.haipro-bridge/outbox/`（目录 `0700`、文件 `0600`），稍后用 `flush` 子命令推送：
  `python3 haipro-node-bridge.py --node-id mac-mini --secret-file ~/.haipro-bridge/mac-mini.key flush --adb-serial <序列号>`
- 常驻运行可用 macOS `launchd` 或 Linux `systemd --user`；把密钥文件路径写进服务配置即可，不要把密钥本身写进 plist/unit 文件。

`command.run` 的命令文件示例（只允许绝对路径，按名字调用）：

```json
{
  "disk-report": ["/bin/df", "-h"],
  "repo-status": ["/usr/bin/git", "-C", "/srv/projects/notes", "status", "--short"]
}
```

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
python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'   # 含本桥接服务的单元与 HTTP 端到端测试
bash system/assistant/test-haipro-host.sh                             # 手机端 Broker 主机测试（含与本服务共享的 HMAC 向量）
```
