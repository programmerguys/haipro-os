# haipro-connect：完全自托管的 HaiPro Connect

`haipro-connect` 是 HaiPro OS 手机端 Connect 客户端（[`ConnectRelayTransport.java`](../../../system/assistant/broker/org/agentos/lab/ConnectRelayTransport.java)）的一套**干净独立、可开源部署**的服务端与桌面端实现（Go）。部署在你自己的一台公网主机上即可：Mac 上只监听 `127.0.0.1` 的 [HaiPro 节点桥](../bridge/README.md) 通过桌面守护进程**主动出站**连到你的中继，手机在任何网络下通过一个 HTTPS 地址访问它。整个链路不需要端口映射，不需要 VPN，也不依赖任何第三方云服务。

完整协议、安全边界和测试清单见 [`docs/haipro-connect.md`](../../../docs/haipro-connect.md)。

| 二进制 | 作用 |
| --- | --- |
| `haipro-connect-server` | 控制面（账号、手机设备公钥、桌面机器、会话引导码、吊销）+ 中继（DPoP 会话交换与请求转发），单二进制，状态是一个 `0600` JSON 文件 |
| `haipro-connect` | 桌面守护进程（出站 WebSocket 隧道、断线指数退避重连）+ Loopback Gate（只转发到 `127.0.0.1` / `::1` 白名单 target）+ CLI：`keygen` `register` `targets` `serve` `status` `proxy` |

这是一个独立的 Go module（`go.mod` 在本目录，需要 Go 1.22+），不参与仓库根目录的构建。外部依赖只有两个：`github.com/coder/websocket` 和 `github.com/hashicorp/yamux`。

## 一键本地联调（Server + Daemon + Bridge + Java 手机端代码）

```bash
python3 flavors/haipro/connect/e2e/four_way.py
```

脚本在临时目录里启动真实进程：自签证书的 `haipro-connect-server`、`haipro-node-bridge.py`（`127.0.0.1`）、`haipro-connect serve`，然后编译手机端 Broker 的原始 Java 源码并运行 `ConnectFourWayE2E`。驱动依次完成设备公钥注册 → session-bootstrap → exchange → DPoP 中继 `/health` → `remote/dispatch` `echo` → `remote/events/poll` 拉回回执和 Mac 端发出的 connector 事件，结束后用 `shutil.rmtree` 清理临时目录。需要 JDK 17+（例如 Homebrew `openjdk@21`）。

## 手动部署

以下示例域名统一使用 `connect.example.com`，换成你自己的域名即可。

### 1. 服务器

```bash
cd flavors/haipro/connect && go build -o bin/ ./cmd/...

# 创建账号：token 只显示或写入一次（0600），服务器只保存它的 SHA-256
bin/haipro-connect-server account create -state-dir ~/.haipro-connect-server -name owner -token-file ./owner.token

# 直接用证书监听 443
bin/haipro-connect-server serve -state-dir ~/.haipro-connect-server \
  -public-url https://connect.example.com -listen :443 -tls-cert fullchain.pem -tls-key privkey.pem

# 或放在 Caddy / nginx 之后（反代需要放行 /connect/v1/tunnel 的 WebSocket）
bin/haipro-connect-server serve -public-url https://connect.example.com -plain-http -listen 127.0.0.1:8080 -trust-forwarded-for
```

本地试用可以用 `-tls-self-signed`，它会在状态目录生成 `dev-tls-cert.pem`，客户端用 `-ca-file` 信任这个证书。管理命令包括 `account list|revoke`、`machines list|revoke`、`client-keys list|revoke`，服务器运行时也能直接执行：写入时加文件锁，服务器下次读取前会重新加载。

### 2. Mac（桌面守护进程）

```bash
haipro-connect keygen                                   # Ed25519 机器身份，~/.haipro-connect/identity.json（0600）
haipro-connect register -server https://connect.example.com -account-token-file ./owner.token -name mac-mini
haipro-connect targets add haipro http://127.0.0.1:8787 # 只接受 127.0.0.1 / ::1 字面地址 + 显式端口
haipro-connect targets check                            # 校验并探测本地端口
haipro-connect serve                                    # 建议用 launchd 常驻；kill -HUP 无感切换隧道（tunnel_epoch，先建后断）
haipro-connect status -account-token-file ./owner.token # 本地状态 + 服务端视角（online / targets）
```

`register` 会打印 `machineId`，同时把服务端的会话签名公钥固定保存到 `config.json`。Gate 用这把公钥在本机**再次**校验会话 token 和手机的 DPoP proof，所以即使中继被攻破，也无法重放请求、改写路径或方法，或者把请求转到别的 target。Gate 转发前会去掉 `Authorization`、`DPoP` 和 `Cookie` 等头部，HaiPro HMAC 头原样透传，节点桥自己的验签仍然端到端有效。

### 2b. 原始 TCP（SSH 直连任意已注册机器）

机器端显式注册一个 loopback TCP 端口（默认什么都不开放；只接受 `tcp://127.0.0.1:PORT` / `tcp://[::1]:PORT`）：

```bash
haipro-connect targets add ssh tcp://127.0.0.1:2222
haipro-connect serve
```

客户端（Mac 等）用 `proxy` 子命令，直接当 `ssh` 的 ProxyCommand：

```bash
ssh -o ProxyCommand="haipro-connect proxy -server https://connect.example.com -account-token-file ./owner.token -machine pixel9 -target ssh" root@pixel9
# 或者映射成本地端口，给 adb / rsync / 任意工具复用
haipro-connect proxy -machine pixel9 -target adb -listen 127.0.0.1:5555
```

`proxy` 第一次运行时在 `~/.haipro-connect/client-key.json`（`0600`）生成 P-256 设备密钥，按手机同一套流程注册、bootstrap、DPoP 换会话；Gate 端再次校验 token 与 DPoP proof。协议细节、Pixel 9（dropbear / sshd）配置步骤和 Android DNS 说明见 [`docs/haipro-connect.md`](../../../docs/haipro-connect.md#raw-tcp-forwarding-tcp-targets-haipro-connect-proxy)。

### 3. 手机

把账号 token 写入 `/data/local/agentos/runtime/haipro/secrets/connect-account.token`（`0600`），然后在 `remote-nodes.json` 中配置节点（字段规则见 [`docs/haipro-phase4.md`](../../../docs/haipro-phase4.md#connect-node-configuration)）：

```json
{
  "id": "mac-mini",
  "transport": "connect",
  "controlPlaneUrl": "https://connect.example.com",
  "machineId": "<register 打印的 machineId>",
  "target": "haipro",
  "accountTokenFile": "/data/local/agentos/runtime/haipro/secrets/connect-account.token",
  "secretFile": "/data/local/agentos/runtime/haipro/secrets/mac-mini.secret",
  "tasks": ["echo", "system.status"]
}
```

再调用一次 `remote/connect/identity '{"register":"mac-mini"}'` 注册设备公钥。之后 `remote/dispatch`、`remote/events/poll` 会自动走自托管 Connect。手机端代码不需要任何改动。

## 测试

```bash
cd flavors/haipro/connect
go test -race ./...         # 单元测试 + 进程内 TLS 集成测试
python3 e2e/four_way.py     # 四端真进程联调
```
