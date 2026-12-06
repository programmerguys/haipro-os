# Taku OS 安全加固后续待办清单（2026-12-03）

> **Archived (2026-12-06):** point-in-time record. The local model gateway, its `taku_magpie` domain and ports 3425/3427/3430 described here were later removed; agy runs inside `taku_broker` and its sign-in lives in `taku_secret_file` (`/data/local/agentos/acp`).

> 基于 [#137](https://github.com/Taku-OS/taku-os/pull/137)（`feat/sec-enforcing-user-hardening`）已落地的 `user/release-keys` + Enforcing SELinux + 非 root 守护进程基线，以及 [security-hardening-audit-2026-12-03.md](security-hardening-audit-2026-12-03.md) 的实机验证与代码审计结果，梳理后续所有待办事项、依赖关系与验收标准。**Track B（B1 ~ B3）已在 [#145](https://github.com/Taku-OS/taku-os/pull/145)（`feat/sec-p0-fixes`）完成代码实现、主机单测、CI 全绿与 Pixel 10a (`stallion`) 真机 Enforcing 闭环验收（构建 `20261203172136`）；Track C（C1 ~ C5）已在叠层分支 `feat/sec-p1-defense-in-depth` 完成代码实现、主机单测与 Pixel 10a (`stallion`) 真机 Enforcing + 对抗探针闭环验收（构建 `20261203195054`）；Track D 尚未启动。**

## 总览路线图

| 阶段 | 主题 | 包含项 | 状态 | 前置依赖 |
| --- | --- | --- | --- | --- |
| Track A | PR #137 合并与发版衔接 | A1 ~ A3 | 进行中（等 Review） | `@programmerguys` Review |
| Track B | P0 安全缺陷清零 | B1 ~ B3（P0-1 ~ P0-3） | PR #145 CI 全绿 + 真机 Enforcing 验收已完成（等 Review） | #137 合入 `main` |
| Track C | P1 纵深防御与运行时密钥隔离 | C1 ~ C5（P1-5 ~ P1-8） | 代码、单测与真机 Enforcing 验收已完成（`feat/sec-p1-defense-in-depth`） | Track B 完成 |
| Track D | 目标机型验收、锁 BL 与发版治理 | D1 ~ D4（P0-4、P2-9） | 未开始 | Track A/B（锁 BL 建议在 Track C 后） |

---

## Track A：PR #137 合并与发版衔接（近期）

- [ ] **A1. 跟进 PR #137 Review 与关联 draft PR 协调**
  - 回应 `@programmerguys` 在 PR #137 的评审意见。
  - 与团队对齐 draft PR #103（`vela/release-signing`）及 #106（`TAKU_RELEASE_HARDENED`）的合并/关闭顺序，避免重复维护两套签名脚本或加固开关。

- [ ] **A2. 重编并刷新 `TakuAgent.apk` pin（切下次正式 ROM 前必做）**
  - **原因**：PR #137 修改了 [HomeAssistantProvider.kt](../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/HomeAssistantProvider.kt)、[HomeFeedProvider.kt](../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/feed/HomeFeedProvider.kt)、[PanelNavigationProvider.kt](../../system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/panels/PanelNavigationProvider.kt) 和 [session.ts](../../system/agent-app/src/model/session.ts)，而 [image/runtime-assets.lock.json](../../image/runtime-assets.lock.json) 目前仍锁定旧版 `0.5.19`（`versionCode=31`）。
  - **动作**：合入后按发版流程重编并发布 `TakuAgent.apk`，更新 `image/runtime-assets.lock.json` 中的 `sha256`、`bytes`、`versionCode`、`url` 和 `sourceInputs`。
  - **验收**：`scripts/pixel9-image.py` 的 `validate_inputs` 校验通过，新 APK 含 fail-closed 与 `/data/local/agentos/runtime/composer-attachments/` 解析逻辑。

- [ ] **A3. 核验 `TakuAudioEngine` 预编译产物与 `user` 变体模型打包**
  - **动作**：在下一次全量 ROM 构建中确认按最新 [system/audio-engine/rom-input-lock.json](../../system/audio-engine/rom-input-lock.json) 编译的 `TakuAudioEngine.apk` / `audio-bridge.jar` 在 `user` 变体下通过 `verify-rom.py` 检查，且离线 ASR/TTS 模型完整进包。

---

## Track B：P0 安全缺陷清零（已完成真机 Enforcing 闭环验收）

- [x] **B1（P0-1）. 修复 Android 17 `platform_app_36` SELinux 域不匹配与 MLS 约束**
  - **已落地**（`feat/sec-p0-fixes`）：将 [image/sepolicy/](../../image/sepolicy/platform_app.te) 中所有裸 `platform_app` 替换为 Android 17 公共属性 `platform_app_all`（覆盖 `platform_app` 与 `platform_app_36`）；为 `taku_broker` / `taku_display` 补 `mlstrustedsubject`、为 `taku_data_file` 补 `mlstrustedobject`（满足 AOSP `private/mls` 对 `platform_app_36:s0:c512,c768` 的 `unix_stream_socket connectto` 与 `sock_file write` 约束）；补齐 `sock_file` / `system_app` `connectto` / `taku_netguard` 策略，并新增 [tests/sepolicy-contract.test.py](../../tests/sepolicy-contract.test.py) 接入 `npm run check:images`。
  - **真机验收通过**（Pixel 10a `20261203172136` Enforcing `user/release-keys`）：6 个 `platform_app_36` 平台 App 全程零 AVC，`org.agentos.audio` 连接 `@taku-audio-config` 无拒绝。

- [x] **B2（P0-2）. 消除 3 个延迟绑定 abstract socket 的开机抢占 DoS 面**
  - **已落地**（`feat/sec-p0-fixes`）：
    1. 在 [image/runtime/taku-runtime.rc](../../image/runtime/taku-runtime.rc) 创建 `/data/local/agentos/runtime/sockets`（`0750 system:system`）。
    2. `taku-account-token`（`TakuAccountTokenServer.java` + `TakuProxyRelay.java`）与 `taku-mirror` / `taku-mirror-<key>`（[VirtualDisplayHost.java](../../system/display/src/org/agentos/lab/VirtualDisplayHost.java) + [DisplaySlot.java](../../system/display/src/org/agentos/lab/DisplaySlot.java) + [DisplayControl.java](../../system/display/src/org/agentos/lab/DisplayControl.java) + 全部 6 处客户端）迁移为 `/data/local/agentos/runtime/sockets/` 下 `0600` 文件系统 socket（含符号链接校验、独占锁、保留底层 `LocalSocket` FD 引用）。
    3. `taku-audio-engine`（[AudioSocket.kt](../../system/audio-engine/src/org/agentos/audio/AudioSocket.kt) + [AudioBridgeReceiver.kt](../../system/audio-engine/src/org/agentos/audio/AudioBridgeReceiver.kt) + [AudioOpenAccessProvider.kt](../../system/audio-engine/src/org/agentos/audio/AudioOpenAccessProvider.kt) + [AudioPipe.kt](../../system/audio-engine/client/org/agentos/audio/AudioPipe.kt)）移除 abstract socket，改为通过 Binder `openFile("content://org.agentos.audio.open-access/cli/attach", "rw")` 传递匿名 `ParcelFileDescriptor.createSocketPair()`（仅放行 Binder UID `0`/`2000`），重编 `TakuAudioEngine.apk` / `audio-bridge.jar` 并刷新 [system/audio-engine/rom-input-lock.json](../../system/audio-engine/rom-input-lock.json)。
    4. 增强 [tests/local-socket-policy.test.py](../../tests/local-socket-policy.test.py) 强制校验上述三类服务零 abstract bind。
  - **真机验收通过**（Pixel 10a `20261203172136` Enforcing）：`/proc/net/unix` 确认仅存在 `/data/local/agentos/runtime/sockets/{taku-account-token,taku-mirror}`，已无 `@taku-account-token` / `@taku-mirror*` / `@taku-audio-engine`；`AudioPipe` 经 Binder `socketpair` 正常返回 `audio.capabilities` 且零 AVC；`taku-device displays.status` 正常返回独立虚拟屏；普通第三方对抗探针 App（UID ≥ 10000）调 `/cli/attach` 报 `SecurityException: PERMISSION_DENIED`、直连两处文件系统 socket 均报 `IOException: Permission denied`。

- [x] **B3（P0-3）. 修复 `127.0.0.1:7890` 回环代理无 `taku-netguard` 防护**
  - **已落地**（`feat/sec-p0-fixes`）：在 [image/runtime/taku-runtime.rc](../../image/runtime/taku-runtime.rc) 为 `service taku_netguard` 补 `group root system`（消除检查 `0750 system:system` 目录时的 `dac_read_search`/`dac_override` AVC）；在 [image/runtime/taku-netguard](../../image/runtime/taku-netguard) 中改为 `-s` 精确匹配系统包 UID，当预装系统版 `com.follow.clash` 或 `/data/local/agentos/network-proxy.auto` 存在时安装 `oem_taku_proxy`（`OUTPUT -o lo -p tcp --sport 7890`），仅放行 UID `0`/`1000`/系统 FlClash UID，对其余用户态监听套接字使用 `-m owner --uid-owner 1-4294967294 -j REJECT --reject-with tcp-reset`（跳过 Linux 6.1 `file == NULL` 的内核 `ctl_sk` 闭端口 RST，同时在握手前拦截第三方仿冒者）；新增 [tests/taku-netguard.test.py](../../tests/taku-netguard.test.py)（含 AOSP `NetUtilsWrapper-1.0` 白名单校验）接入 `npm run check:images`。
  - **真机验收通过**（Pixel 10a `20261203172136` Enforcing）：`taku_netguard` 零 DAC AVC；空端口 `127.0.0.1:7890` 3 ms 内即时返回 `Connection refused`（无超时）；`127.0.0.1:3425` 对 UID 2000 1 ms 返回 `Connection refused`；停掉 FlClash 后普通第三方 App（UID ≥ 10000）监听 `127.0.0.1:7890` 在握手前被拦截，0 连接建立。

---

## Track C：P1 纵深防御与运行时密钥隔离（已完成真机 Enforcing 闭环验收）

- [x] **C1（P1-5a）. 运行时密钥隔离：拆分 `taku_secret_file` 与 `taku_agent_worker` 域**
  - **已落地**（`feat/sec-p1-defense-in-depth`）：在 [image/sepolicy/file.te](../../image/sepolicy/file.te) 与 [image/sepolicy/file_contexts](../../image/sepolicy/file_contexts) 定义独立文件类型 `taku_secret_file`（覆盖 `/data/local/agentos/{magpie,ai/credentials,private}(/.*)?`）及 `taku_codex_exec`；新增 [image/sepolicy/taku_agent_worker.te](../../image/sepolicy/taku_agent_worker.te) 通过 `domain_auto_trans(taku_broker, taku_codex_exec, taku_agent_worker)` 隔离 Codex 及其工具子进程，以编译期 `neverallow` 禁止 `taku_agent_worker` 与 `taku_system_app` 访问 `taku_secret_file`，并禁止 `taku_agent_worker` 直连 `taku_system_app:unix_stream_socket connectto`（Supabase JWT socket）；补充 [image/apply-system-uid-cli-patch.py](../../image/apply-system-uid-cli-patch.py) 与 [system-uid-cli-package.patch](../../image/system-uid-cli/system-uid-cli-package.patch) 修复 AOSP `SettingsService` / `DeviceConfigService` / `Content` 对非 root `Process.SYSTEM_UID`（1000）返回 `null` callingPackage 触发 `AppOpsService.checkPackage` NPE 的框架缺陷，恢复 `taku_broker` / `taku_agent_worker` 标准 `settings` / `content` / `device_config` 写入能力。
  - **真机验收通过**（Pixel 10a `20261203195054` `user/release-keys` Enforcing）：Codex 运行在 `u:r:taku_agent_worker:s0`，常态 `taku-plugin list` / `status` 与 `taku-device displays.status` 零 AVC；通过 `taku-plugin install /data/local/agentos/magpie/gateway.key probe` 触发 `taku_agent_worker` 访问 `taku_secret_file` 时返回 `Permission denied (os error 13)` 并产生内核 Enforcing 审计 `avc: denied { search } scontext=u:r:taku_agent_worker:s0 tcontext=u:object_r:taku_secret_file:s0 tclass=dir permissive=0`。

- [x] **C2（P1-5b）. 收窄 `system_app.te` 对 `taku_data_file` 的访问范围**
  - **已落地**（`feat/sec-p1-defense-in-depth`）：新增 [image/sepolicy/seapp_contexts](../../image/sepolicy/seapp_contexts) 与 [image/sepolicy/taku_system_app.te](../../image/sepolicy/taku_system_app.te) 将 `org.agentos.assistant` 切入专用域 `taku_system_app` 并删除通用 `image/sepolicy/system_app.te`；同步更新 [taku_broker.te](../../image/sepolicy/taku_broker.te)、[taku_display.te](../../image/sepolicy/taku_display.te) 与 [tests/sepolicy-contract.test.py](../../tests/sepolicy-contract.test.py)。
  - **真机验收通过**（Pixel 10a `20261203195054` Enforcing）：`org.agentos.assistant` 运行在 `u:r:taku_system_app:s0:c512,c768` 且全程零 AVC；`system_ext_sepolicy.cil` 确认已无通用 `system_app` 访问 `taku_data_file` / `taku_broker` 的规则；`readSystemAi`、`accounts/read`、`taku_account/status`、`jev/status` 与 `appPermissions` 全部正常。

- [x] **C3（P1-6）. 移除 `untrusted_app_all` 对 `taku_broker` 的直连权限**
  - **已落地**（`feat/sec-p1-defense-in-depth`）：从 [image/sepolicy/taku_broker.te](../../image/sepolicy/taku_broker.te) 删除 `untrusted_app_all` 的 `binder_call` 与 `unix_stream_socket connectto`；收紧 [PluginCli.java](../../system/assistant/broker/org/agentos/lab/PluginCli.java) 对端 UID 校验（仅放行 `0` / `SYSTEM_UID`）。
  - **真机验收通过**（Pixel 10a `20261203195054` Enforcing）：临时第三方对抗探针 APK（`u:r:untrusted_app_34`，UID ≥ 10000）直连 `@taku-agent-native` / `@taku-agent-account` / `@taku-audio-config` 全部在内核 SELinux 层返回 `IOException: Permission denied`（`avc: denied { connectto } scontext=u:r:untrusted_app_34... tcontext=u:r:taku_broker:s0 permissive=0`）；默认 `deny` 下 `content://org.agentos.assistant.open-access` 返回 `PERMISSION_DENIED`，经 Permission Center 临时授权后经 `taku_system_app` Binder 网关正常返回 `readSystemAi`（测后已恢复 `deny` 并卸载探针 APK）。

- [x] **C4（P1-7）. `taku-netguard` IPv6 fail-closed & `magpie:3425` 应用层 Bearer Token**
  - **已落地**（`feat/sec-p1-defense-in-depth`）：[image/runtime/taku-netguard](../../image/runtime/taku-netguard) 对 `ip6tables-wrapper-1.0` 严格 fail-closed，并新增 `oem_taku_ai_internal` 将内部端口 `127.0.0.1:3427` 锁定给 `uid=0` 与 `uid=1000, gid=2950`（仅 `taku_magpie`）；新增纯 C11 IPv4-only 鉴权代理 `adapters/magpie-runtime/magpie-gate.c`（`taku-magpie.rc` 以 `group 2950 system inet` 启动并在 `post-fs-data` 清理旧密钥），每次启动生成 256-bit `0600` `/data/local/agentos/magpie/gateway.key`（位于 `taku_secret_file` 目录）并在 `127.0.0.1:3425` 执行常量时间 Bearer 校验后转发至 `magpie-runtime`（`127.0.0.1:3427`）；通过 `MagpieGatewayAuth.java` 接入全部 6 处 broker/Codex 客户端，并新增 `tests/magpie-gate.test.py` 与扩展 [tests/taku-netguard.test.py](../../tests/taku-netguard.test.py) 接入 `npm run verify`。
  - **真机验收通过**（Pixel 10a `20261203195054` Enforcing）：`taku-magpie-gate` 与 `magpie-runtime` 运行在 `u:r:taku_magpie:s0`（`uid=1000, gid=2950`），监听仅限 IPv4 `127.0.0.1:{3425,3427,3430}`；`taku_broker` 持每启动 `gateway.key` 经 `taku-magpie-gate` 鉴权通过（`readSystemAi` 返回 `"connected":true`）；第三方 `untrusted_app_34` 与 `shell`（UID 2000）访问 `127.0.0.1:{3425,3427,3430}` 和 `[::1]:{3425,3427,3430}` 均在 1–63 ms 内被 `taku-netguard` IPv4/IPv6 链即时 TCP RST 拒绝（`ECONNREFUSED`）。

- [x] **C5（P1-8）. 加固 `AppPermissionPolicy` `auto` 模式的第三方 `android:label` 注入面**
  - **已落地**（`feat/sec-p1-defense-in-depth`）：加固 [AppPermissionPolicy.java](../../system/assistant/broker/org/agentos/lab/AppPermissionPolicy.java) `auto` 模式：对 `android:label` 执行单行清洗（剥离 ISO 控制字符、BiDi/零宽字符与换行分隔符，48 字符截断），用 `<UNTRUSTED_APP_METADATA_JSON>` 显式隔离不可信元数据，并对所有具备联网能力的非本地安装第三方 App 直接确定性拒绝全部权限（不触发 LLM gatekeeper）；在 [AppPermissionPolicyTest.java](../../system/assistant/tests/org/agentos/lab/AppPermissionPolicyTest.java) 补充回归单测。
  - **真机验收通过**（Pixel 10a `20261203195054` Enforcing）：商店归因（`-i com.android.vending`）且携带 `INTERNET` 与多行 Prompt 注入 `android:label` 的第三方探针 APK 在 `mode="auto"` 下被确定性拒绝全部 4 项权限（`PERMISSION_DENIED`，`autoReason="Network-capable third-party app; manual approval required."`）。

---

## Track D：目标机型验收、Bootloader 锁定与发版治理

- [ ] **D1. Pixel 9 (`tokay`) 全量 `user/release-keys` 出包 + 冷启 + OTA 闭环验收**
  - 基于合入 #137（并刷新 `TakuAgent.apk` pin）后的 `main` 执行一次完整 `tokay` `user/release-keys` 冷构建、签名、真机冷启、银行 App 抽检，以及同签名链增量 OTA 升级验证。

- [ ] **D2（P0-4）. AVB 自定义公钥锁 Bootloader（`YELLOW` 态）演练与上线**
  - 在 `tokay`（及后续 `stallion`）冷启与 OTA 稳定后，使用已验证的 `SHA256_RSA4096` / `flags=0` 签名链走 `avb_custom_key` 执行锁 BL 演练，验证 `YELLOW` 态正常开机、OTA 升级与异常回滚流程，补齐物理接触 `fastboot boot`（Evil-Maid）防线。
  - **已知边界**：自定义密钥锁 BL 产生 `YELLOW`（`SELF_SIGNED`）而非原厂 `GREEN`，因此不会改变 Revolut 等强依赖原厂硬件证明 + Play Integrity `DEVICE`/`STRONG` 应用的拦截行为（该类应用需走 OEM/Google GMS+CTS 认证路线）。

- [ ] **D3（P2-9）. 正式发版卫生与密钥托管治理**
  - **发版渠道与属性**：将 [image/taku-core.mk](../../image/taku-core.mk#L62) 的 `ro.taku.image.channel=development` 与 [image/taku.mk](../../image/taku.mk#L12) 的 `canary` OTA 地址切为正式发版配置；评估是否清理 `ro.lineage.*` / `UNOFFICIAL` 属性以降低严格检测器的自定义 ROM 指纹信号。
  - **发版签名私钥托管**：将 `releasekey` / `platform` / `apex/*` / `avb.pem` 从构建机本地磁盘迁移至离线签名机或 KMS/HSM，建立冷备与权限审批流程（绝不与测试密钥混用）。
  - **`knownSigner` 证书审计**：核查 [system/assistant/res/values/ime_replies.xml](../../system/assistant/res/values/ime_replies.xml#L3) 与 [system/inputmethod/rom-input-lock.json](../../system/inputmethod/rom-input-lock.json#L10) 中固定的 `TakuInputMethod.apk` 签名证书（`2052b7ae...`）是否归属于受控正式 release keystore。

- [ ] **D4. 机型分支独立推进与本机空间清理（可选）**
  - 如需将 Pixel 10a (`stallion`) 正式并入主线，从 `feat/stallion-pixel10a-build` 单独整理并提机型 PR（保持与安全加固 PR 解耦）。
  - 待 PR #137 合并后，清理本机临时验证 worktree（`out/worktrees/stallion-hardened-verify`）及本地验证构建产物（`out/local-hardened-verify/`）释放磁盘。
