# HaiPro OS 双向无感热更（`flavors/haipro/ota/`）

一套热更引擎，两条触发通道：

- **Pull（手机主动）**：手机上说一句「检查并更新 HaiPro OS」，Agent 调 `ota/check` → `ota/apply`；
- **Push（Mac mini 推送）**：`ota-push.py` 经节点桥接服务发一条签名的 `ota.apply` 事件，手机下一次 `remote/events/poll` 收到后调用**同一个** `ota/apply` 执行器，结果经 `ota.report` 回传 Mac。

只用 Python 3 标准库（Ed25519 签名额外用 `openssl` 命令行）。所有密钥都放在仓库之外。

## 组成

| 文件 | 作用 |
| --- | --- |
| [`ota-publish.py`](ota-publish.py) | 计算产物大小与 SHA-256，复制到 `--out-dir`，生成签名 `manifest.json`；另有 `gen-key`、`public-key`、`verify` 子命令 |
| [`ota-serve.py`](ota-serve.py) | 只读 HTTP 分发：只提供 `GET /manifest.json` 与清单里列出的文件；默认只绑定 `127.0.0.1`；`--announce-url` 启动后顺带推送一次 |
| [`ota-push.py`](ota-push.py) | 向已配对手机推送签名 `ota.apply` 指令（桥接队列或 `--adb`），`--wait` 等待手机回报 |
| [`otalib.py`](otalib.py) | 共享的清单格式、签名/验签、产物校验 |
| [`hot-bundle-publish.py`](hot-bundle-publish.py) | Taku Agent 热 JS 包签名（`haipro.hot-bundle/1`，同一 Ed25519 密钥格式）、`trust` 输出只读信任锚、`drill-commands` 打印毒包演练 adb 命令；`sign-split` / `verify-split` 签发和复核 `haipro.hot-bundle/2` 拆包（`vendor.hbc` + `app.hbc`，`delta/` 里只放 KB 级补丁）；`sign-overlay` 签发 `haipro.hot-bundle/3` 覆盖层（`vendor.hbc` → `overlay.hbc` → `app.hbc`，vendor/app 以 `reuse` 复用 `baseBuildId` 的文件，`delta/` 里只有 manifest 和几 KB 的 `overlay.hbc`，超过 256 KiB 提示压实）；手机端是 A/B 双槽安全带，见 [执行契约](../../../docs/HOT_RELOAD_EXECUTION_CONTRACT.md) |
| [`hpdiff.py`](hpdiff.py) | HPD1 确定性二进制差分（bsdiff 的复制加差/追加/寻址模型 + zlib），补丁绑定 base 与结果的 SHA-256；手机端 `HotBundleDelta.kt` 只用 `java.util.zip` 还原 |
| [`../bridge/haipro-node-bridge.py`](../bridge/haipro-node-bridge.py) | 新增 `ota.report` 任务：把手机回报写成 `<state-dir>/ota-reports/<requestId>.json`（`0600`） |
| `system/assistant/broker/.../OtaUpdateManager.java` | 手机端统一执行器（`ota/config`、`ota/check`、`ota/apply`、`ota/status`） |
| `.../OtaSelfTest.java`、`.../OtaNativeHealth.java` | 换包前的独立进程自检；换包后经原生 socket 的端到端自检 |

## 清单格式

```json
{"schema": "haipro.ota-signed/1",
 "payload": "{\"artifacts\":{\"broker\":{\"file\":\"agentos-task-broker.jar\",\"sha256\":\"…\",\"size\":123}, …},\"baseUrl\":\"https://…\",\"channel\":\"haipro\",\"createdAt\":1800000000,\"flavor\":\"haipro\",\"gitSha\":\"…\",\"schema\":\"haipro.ota-manifest/1\",\"version\":\"…\"}",
 "signature": {"alg": "ed25519", "keyId": "ed25519:<16 hex>", "value": "<base64>"}}
```

- 签名覆盖 `payload` 的**原文字节**，两端都不重新序列化。`hmac-sha256` 的值是小写 hex，`ed25519` 的值是 64 字节签名的 base64。
- `keyId`：`hmac:` + SHA-256(密钥) 前 16 位 hex，或 `ed25519:` + SHA-256(公钥 SPKI DER) 前 16 位。手机要求算法与指纹都和本机配置一致，清单无法自己挑一个更弱的校验方式。
- 组件只有 `broker`、`assistant`（`org.agentos.assistant`）、`agent`（`org.agentos.agent`）；`file` 只能是文件名（不能带路径），不允许绝对 `url`。
- `createdAt` 比手机上次成功应用的更早时拒绝（防止重放旧的合法清单降级），只有手机上手动 `allowDowngrade` 才放行，远程推送永远不能降级。

## Mac mini：生成密钥并发布

```bash
# 1. 生成签名密钥（推荐 Ed25519：手机只保存公钥）。不会覆盖已有文件，权限 0600。
python3 flavors/haipro/ota/ota-publish.py gen-key --alg ed25519 --out ~/.haipro-ota/signing.pem
#    macOS 自带的 LibreSSL 可能不支持 Ed25519，可设 OPENSSL=/opt/homebrew/opt/openssl@3/bin/openssl，
#    或改用 --alg hmac-sha256（密钥文件也要推送到手机，见下文）。

# 2. 打印手机 ota/config 需要的内容（只有公钥 / 指纹，没有私钥）
python3 flavors/haipro/ota/ota-publish.py public-key --signing-key ~/.haipro-ota/signing.pem

# 3. 构建后发布（不带产物参数时自动取标准产物：system/assistant/out/task-broker.jar、
#    system/assistant/out/AgentOSAssistant.apk、system/agent-app/out/TakuAgent.apk）
python3 flavors/haipro/ota/ota-publish.py --signing-key ~/.haipro-ota/signing.pem \
  --out-dir ~/.haipro-ota/www --base-url http://<Mac 的私有网络主机名>:8788

# 4. 分发（默认只听 127.0.0.1；要让手机直连就显式绑定私有网卡地址，例如 Tailscale）
python3 flavors/haipro/ota/ota-serve.py --dir ~/.haipro-ota/www --bind <Tailscale 地址> --port 8788
```

`publish` 先写产物、最后原子写 `manifest.json`，并在写出前自验一遍签名和每个产物的 SHA-256。
`verify --manifest … --dir …` 可以随时复核目录里的文件没被改过。

## 手机：一次性配置

```bash
URI=content://org.agentos.assistant.open-access
adb shell content call --uri $URI --method ota/config --arg "'{
  \"alg\":\"ed25519\",\"publicKey\":\"<public-key 打印的 publicKey>\",
  \"manifestUrl\":\"http://<Mac 的私有网络主机名>:8788/manifest.json\",
  \"trustedHosts\":[\"<Mac 的私有网络主机名>\"],
  \"allowRemotePush\":true,\"pushNodes\":[\"mac-mini\"]}'"
```

- `manifestUrl` 与清单里的 `baseUrl` 必须是 `https://`，或 `http://` 且主机名列在 `trustedHosts` 里；不能带账号密码、查询参数。下载不跟随重定向。
- 手机端 Ed25519 验签依赖系统自带的安全提供者；若 `ota/config` 返回 `OTA_ED25519_UNAVAILABLE`，改用 `hmac-sha256`。
- HMAC 方式：`{"alg":"hmac-sha256","hmacSecretFile":"/data/local/agentos/runtime/haipro/secrets/ota.key"}`，密钥文件按 `bridge/README.md` 的方式 `adb push` 后 `chmod 600`。配置里直接写 `secret`/`key`/`token` 会被拒绝，`ota/config` 只返回 `keyId` 指纹。
- 远程推送默认关闭；`allowRemotePush:true` 且节点在 `pushNodes` 里才会执行。该节点的 `remote-nodes.json` 条目还要在 `tasks` 里加上 `ota.report`，结果才能回传（Mac 端桥接服务的 `--tasks` 也要包含 `ota.report`）。
- 可选：`brokerPath`（默认 `/system_ext/framework/agentos-task-broker.jar`）、`stagingRoot`（默认 `/data/local/tmp/haipro-ota-staging`）、`backupRoot`（默认 `/data/local/tmp/haipro-backup`）、`watchdogSeconds`（默认 15，5–120）。

## Pull：手机主动检查并更新

```bash
adb shell content call --uri $URI --method ota/check
adb shell content call --uri $URI --method ota/apply                       # 异步，立刻返回 jobId
adb shell content call --uri $URI --method ota/apply --arg "'{\"dryRun\":true}'"   # 只验签、下载、自检
adb shell content call --uri $URI --method ota/status
```

内置技能 `haipro-personal-workflow` 第 9 节教 Agent 用同样的调用，所以在手机里说「检查并更新 HaiPro OS」即可。

## Push：Mac 推送

```bash
# 节点桥接服务需要启用 ota.report（回报写到 ~/.haipro-bridge/ota-reports/）
python3 flavors/haipro/bridge/haipro-node-bridge.py --node-id mac-mini --secret-file ~/.haipro-bridge/mac-mini.key \
  serve --tasks echo,system.status,ota.report

# 推送并最多等 10 分钟回报（退出码：0 成功/已最新/已验证，1 失败/回滚/拒绝，3 超时）
python3 flavors/haipro/ota/ota-push.py --node-id mac-mini --secret-file ~/.haipro-bridge/mac-mini.key \
  --manifest-url http://<Mac 的私有网络主机名>:8788/manifest.json --wait 600

# 或者把清单内联进事件（≤ 8 KB；产物从 payload.baseUrl 或手机配置的 manifestUrl 同目录下载）
python3 flavors/haipro/ota/ota-push.py --node-id mac-mini --secret-file ~/.haipro-bridge/mac-mini.key \
  --manifest-file ~/.haipro-ota/www/manifest.json --wait 600

# 手机没走 Connect / 轮询时，用 adb 直接送达 remote/ingest
python3 flavors/haipro/ota/ota-push.py … --adb --adb-serial <序列号>
```

推送事件本身用节点密钥 HMAC 签名（伪造不了「来自受信任节点」），清单再用 OTA 密钥签名（节点被攻破也伪造不了产物），两道签名互相独立。同一个 `--request-id` 重发只入队一次。

## 手机端执行流程（`ota/apply`）

1. **验签**：信封格式、算法与指纹、签名、payload 结构、`createdAt` 不早于上次成功应用的版本。
2. **预检**：Broker 所在目录可写（overlay 需事先 `adb remount` 过一次）、备份目录可建；不满足立刻中止，一个字节都不下载。
3. **下载**：只下载 SHA-256 与当前已安装不同的组件，到 `<stagingRoot>/<gitSha>/`（`0700`），边下边算 SHA-256，超长、短缺、SHA 不符立即删除并中止。
4. **换包前自检**：新 Broker jar 用独立 `app_process` 跑 `OtaSelfTest`（入口类能加载链接、OTA 引擎能启动），15 秒超时，不通过就中止。`dryRun` 到此结束。
5. **APK**：先 Assistant 后 Agent，严格 `pm install -r`（保留用户数据，从不 uninstall、从不清数据），装完核对 `pm path` 指向的 `base.apk` SHA-256。
6. **Broker**：把当前 jar 连同 `selinux.txt`、`permissions.txt`（owner/group/mode）备份到 `<backupRoot>/<gitSha>/ota-<时间戳>/`；写 `pending` 记录；把新 jar 复制到同目录临时文件，`chown`/`chmod`/`chcon` 成原来的 `root:root 0644` 与原 SELinux context，核对 SHA-256 后**原子 rename** 覆盖；Broker 退出，init 用新 jar 重启。
7. **15 秒看门狗**：新 Broker 启动后（拿到 broker 锁之后）若有 `pending`，先计启动次数，再要求在 `watchdogSeconds` 内经自己的原生 socket 成功回答一次 `ota/status`。超时、自检失败、或连续 3 次启动都没走到这一步（崩溃循环），就把备份 jar 原样放回、退出，init 重新拉起旧 jar，旧 jar 记录 `rolled_back`。
8. **结果**：`ota/status` 返回状态、旧/新 Broker SHA、gitSha、耗时、是否回滚、各步骤时间；推送触发的结果还经 `ota.report` 回传，失败时由心跳轮询定时重试（最多 20 次）。

为什么看门狗不是一个独立脚本：init 重启服务时会杀掉整个进程组，Broker 起的任何子进程都活不过那次重启。所以采用 A/B 槽位的思路：换包前写好 `pending`，新 jar 自己证明健康后才「标记成功」，否则自己恢复旧 jar。判断现在跑的是哪个 jar 只看 live 文件的 SHA-256，所以中断的换包、手动恢复也能正确收尾。

## 权限前提与已知限制

- Broker 在 ROM 里以 `system` 用户、`taku_broker` SELinux 域运行（`image/runtime/taku-runtime.rc`、`image/sepolicy/taku_broker.te`）。该域默认**不能**写 `/system_ext`、`/data/local/tmp`，也不能 `chcon`。热更引擎在任何一步缺权限时都会在动手前中止（`OTA_BROKER_READONLY`、`OTA_STAGING_UNAVAILABLE`、`OTA_CHCON_FAILED` 等），不会留下半套更新。要在 enforcing 的正式镜像上使用，需要在镜像里为这条路径补 SELinux 规则（或换成一个专用的 root 服务来执行替换步骤），这一步属于镜像变更，本 PR 不包含。userdebug 开发机上热推送脚本已做过 `adb root` + `adb remount`，能否直接使用取决于设备当前的 SELinux 模式。
- 新 jar 在进入 `TaskBroker.main` 的 OTA 钩子之前就崩溃（例如 dex 损坏）时，引擎无法自救；SHA-256 校验和换包前的 `OtaSelfTest` 就是为了在换包前排除这种情况。仍发生时，用 `ota/status` 里的 `backupJar` 和 `hotpush-wifi.sh --broker <备份>` 手动恢复。
- APK 不自动回滚（`pm install -r` 失败时不会动 Broker；已成功安装的 APK 保留，并记在 `installed` 里）。
- 首次启用需要先用 `hotpush-wifi.sh` 把包含本功能的 Broker 推上去一次；之后的更新都能走 OTA。
- 将来修改 `pending` 记录的格式必须保持向后兼容：回滚后读取它的是旧 jar。
