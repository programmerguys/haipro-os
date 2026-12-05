# HaiPro OS 定制层（`flavors/haipro/`）

## 定位

HaiPro OS 是基于开源 [Taku OS](https://github.com/Taku-OS/taku-os) 构建的个人 AI 手机发行版与 Fork 样板，保留 Taku OS 核心系统架构、包名与安全隔离，仅通过独立 `flavors/haipro/` 定制层实现品牌个性化、独立 OTA 频道与预装个人助理工作流技能，方便长期无痛同步上游更新。

设计原则：

- **只增不改**：定制内容集中在 `flavors/haipro/`，Phase 1 对上游文件的唯一改动是在 [`AgentSkills.java`](../../system/assistant/broker/org/agentos/lab/AgentSkills.java) 的内置列表末尾追加一项（以及对应测试）；Phase 2 的接线点见文末「Phase 2」一节。上游以后再加内置技能时，这一行可能出现一次很小的合并冲突，保留双方条目即可。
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
