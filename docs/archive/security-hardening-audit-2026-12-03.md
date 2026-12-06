# Taku OS Hardened `user/release-keys` Verification & Security Audit (2026-12-03)

> **Archived (2026-12-06):** point-in-time record. The local model gateway, its `taku_magpie` domain and ports 3425/3427/3430 described here were later removed; agy runs inside `taku_broker` and its sign-in lives in `taku_secret_file` (`/data/local/agentos/acp`).

> Companion to [security-review-2026-11-30.md](security-review-2026-11-30.md). Records the real-device verification of the Enforcing SELinux + non-root daemon + release-key signed `user` build on Pixel 10a (`stallion`, Android 17 / LineageOS 24) and the prioritized code-level security findings for follow-up hardening.

## 1. Scope & Verified Build Baseline

| Item | Value |
| --- | --- |
| Reference device | Google Pixel 10a (`stallion`), Android 17 (API 37, LineageOS 24) |
| Build ID verified on device | `20261202120301` (`user` / `release-keys`) |
| SELinux mode | `Enforcing` (`getenforce=Enforcing`) |
| Persistent `u:r:su:s0` daemons | `0` (`taku_broker`, `taku_display`, `taku_resolver`, `taku_magpie` all run as `UID 1000` in dedicated enforcing domains) |
| Bootloader state during test | Unlocked (`ORANGE`, pre-AVB-lock verification) |
| Scope boundary | Real-device checks ran on a local `stallion` build incorporating this PR's hardening commits; `tokay` (Pixel 9) full-ROM acceptance and locked-bootloader (`YELLOW` via `avb_custom_key`) verification remain separate milestones. |

### What Landed in This Hardening Wave

1. **Open-access fail-closed & sensitive-app protection**
   - Closed fail-open gaps across `HomeAssistantProvider`, `HomeFeedProvider`, and `WorkspacePolicy` so ordinary third-party callers cannot bypass the central App Permission Center (`content://org.agentos.assistant.permissions`) or launch sensitive packages (banking, wallet, authenticator, password manager) without authorization.
2. **Non-root daemon identity migration (`UID 0 -> UID 1000`)**
   - Updated peer-credential and Binder UID checks across `NativeClient`, `AccountStatus`, `AssistantAccounts`, `ChatWorkspacePreview`, `EngineConfig`, `NotebookProvider`, `ImeReplies`, and host probes to accept `Process.SYSTEM_UID` (`1000`) alongside `0`.
   - Migrated shared runtime storage from app-private `/data/user/0/org.agentos.assistant/files/runtime` to `/data/local/agentos/runtime` (owned by `system:system`, labeled `taku_data_file` in `post-fs-data`).
3. **Enforcing SELinux policy & `taku-netguard`**
   - Added dedicated enforcing SELinux domains in [image/sepolicy/](../../image/sepolicy/taku_broker.te) (`taku_broker`, `taku_display`, `taku_resolver`, `taku_magpie`, `taku_netguard`).
   - Replaced inline `iptables` calls inside `magpie` and `taku-runtime-start` with boot-time oneshot [image/runtime/taku-netguard](../../image/runtime/taku-netguard) using AOSP `iptables-wrapper-1.0` / `ip6tables-wrapper-1.0` (`netutils_wrapper`) and `oem_taku_*` chains to restrict loopback ports `53`, `3425`, `3426`, and `3430` before daemons start (`sys.taku.netguard_done=1`).
4. **Hardened `user` build defaults & immutable Codex prebuilts**
   - Set `TAKU_RELEASE_HARDENED ?= true` in [image/taku-core.mk](../../image/taku-core.mk) and `TAKU_BUILD_VARIANT` default `user` in [image/build.sh](../../image/build.sh) / [scripts/pixel9-image.py](../../scripts/pixel9-image.py).
   - Shipped Codex runtime binaries (`taku-codex-runtime`, `taku-code-mode-host`) directly in `/system_ext/bin` instead of extracting tarballs to writable `/data` at runtime.
   - Gated development/RE packages (`TakuGodMode`, `taku-adb`, `taku-rea-*`, `rea-provider`, codex archives) behind `TAKU_RELEASE_HARDENED=false`, removed the exported `JevTestTrigger` receiver from [system/assistant/AndroidManifest.xml](../../system/assistant/AndroidManifest.xml), and enforced all invariants in [image/verify-artifacts.py](../../image/verify-artifacts.py).
5. **Release-key signing pipeline (Android 17 verified)**
   - Added [image/sign-release.py](../../image/sign-release.py), [scripts/make-release-keys.py](../../scripts/make-release-keys.py), and [tests/release-signing.test.py](../../tests/release-signing.test.py) (building on draft PR #103 `vela/release-signing`) with Android 17 target-files fixes for read-only key mounts, `extra_recovery_keys`, installed-APK filtering, V2-stripped third-party `PRESIGNED` APKs, and `--verify-only`.

---

## 2. Real-Device Verification Matrix (Pixel 10a `stallion`)

### 2.1 Layer 0 — OS, SELinux, Daemons, Netguard & AVB

| Check | Observed Result | Status |
| --- | --- | --- |
| `ro.build.type` / `ro.build.tags` | `user` / `release-keys` | Pass |
| `ro.debuggable` / `ro.adb.secure` | `0` / `1` (`adb root` refused: `adbd cannot run as root in production builds`) | Pass |
| `getenforce` | `Enforcing` | Pass |
| Persistent `u:r:su:s0` processes | `0` | Pass |
| `sys.taku.netguard_done` | `1` (`oem_taku_ai`, `oem_taku_ai_web`, `oem_taku_dns` installed via `iptables-wrapper-1.0`) | Pass |
| Core daemons (`taku_magpie`, `taku_resolver`, `taku_broker`, `taku_display`) | All running as `UID 1000` in `u:r:taku_*:s0`; `VirtualDisplayHost` active (`displayId=2`) | Pass |
| Dev/RE artifacts (`TakuGodMode`, `taku-adb`, `taku-rea-*`, `JevTestTrigger`) | Absent from signed image | Pass |
| AVB signing chain (`signed-img.zip`) | `vbmeta.img`, `vbmeta_system.img`, `vbmeta_vendor.img` all signed with `SHA256_RSA4096`, `flags=0`, unified root pubkey SHA-256 `65260bbca920d541...`, covering `boot`, `init_boot`, `dtbo`, `pvmfw`, `vendor_boot`, `vendor_kernel_boot`, `vendor_dlkm`, `system`, `system_ext`, `product`, `system_dlkm`, `vendor` | Pass |

### 2.2 Layer 1 & Layer 2 — Attestation, Root Detectors & Banking / Fintech Apps

All app checks performed cold launch and navigation through onboarding/risk checks up to the interactive login screen without entering user credentials.

| App / Detector | Package | Result | Notes |
| --- | --- | --- | --- |
| Key Attestation | `io.github.vvb2060.keyattestation` | Expected | Valid Google hardware attestation root (green) + unlocked bootloader state (yellow/orange). |
| Native Detector | `io.github.vvb2060.mahoshojo` (default) | Pass (BL only) | Only `Bootloader Unlocked` flagged; zero root/su/Magisk/Zygisk/SELinux/debuggable findings. Strict mode additionally flags `Custom ROM` / `LineageOS` due to `ro.lineage.*` properties (see P2-9). |
| Play Integrity Checker | — | Expected Fail | `MEETS_BASIC_INTEGRITY`, `MEETS_DEVICE_INTEGRITY`, `MEETS_STRONG_INTEGRITY` fail on unlocked bootloader without Google-certified factory `GREEN` Verified Boot. |
| **PayPal** | `com.paypal.android.p2pmobile` | **Pass** | Reached login form cleanly; no root/tamper block. |
| **Wise** | `com.transferwise.android` | **Pass** | Reached email login form cleanly; no root/tamper block. |
| **Chase** | `com.chase.sig.android` | **Pass** | Reached sign-in form cleanly; no root/tamper block. |
| **DBS digibank SG** | `com.dbs.sg.dbsmbanking` | **Pass** | Reached User ID / PIN login form cleanly; no root/tamper block. |
| **招商银行 (CMB)** | `cmb.pb` (`v14.4.0`, official APK) | **Pass** | Passed environment risk check and reached phone/password login screen. |
| **支付宝 (Alipay)** | `com.eg.android.AlipayGphone` (`v12.12.60.8000`, official APK) | **Pass** | Passed security check and reached account login screen. |
| **Revolut** | `com.revolut.revolut` | **Blocked** | Refused at launch (`Device Integrity requirements`, diagnostic code `4162`). Revolut enforces Titan M2/StrongBox Key Attestation requiring `GREEN` factory Verified Boot + Play Integrity `DEVICE`/`STRONG` + Play Store installer provenance. |

**Takeaway on banking compatibility (6 / 7 passed):**
- Enforcing SELinux + `user/release-keys` + removing `su` / `ro.debuggable=1` / dev RE tooling is sufficient to clear standard root, tamper, and environment checks used by major domestic and international banks and wallets (CMB, Alipay, Chase, DBS, PayPal, Wise) **even with an unlocked bootloader**.
- Apps that strictly require Google Play Integrity `DEVICE`/`STRONG` or hardware Key Attestation `GREEN` (`verifiedBootState=VERIFIED` with OEM factory key, such as Revolut) cannot be satisfied by any unlocked or custom-key ROM (`avb_custom_key` yields `YELLOW` / `SELF_SIGNED`, not `GREEN`). That boundary requires OEM-level Google GMS/CTS certification.

---

## 3. Code-Level Security Audit & Follow-Up Backlog

The following 9 issues were verified against the hardened source tree and runtime logs. They are ordered by severity for follow-up PRs.

### P0 — Fix Immediately

#### P0-1. Android 17 `platform_app_36` SELinux Domain Mismatch
- **Where:** [image/sepolicy/platform_app.te](../../image/sepolicy/platform_app.te), [image/sepolicy/taku_broker.te](../../image/sepolicy/taku_broker.te) (lines 7, 69, 81)
- **Finding:** On Android 17 (API 37), platform-signed apps targeting `targetSdk=36` (including `org.agentos.audio`, `org.agentos.assistant`, `org.agentos.agent`, `org.agentos.memory`, `org.agentos.notebook`, `org.agentos.surfaces`) run in SELinux domain `platform_app_36`, not `platform_app`. Real-device `auditd` logs recorded `avc: denied { connectto }` from `scontext=u:r:platform_app_36:s0` (`org.agentos.audio`) to `tcontext=u:r:taku_broker:s0` on `@taku-audio-config`.
- **Remediation:** Grant the intended socket/Binder rules to both `platform_app` and `platform_app_36` (or verify `seapp_contexts` / `targetSdkVersion` alignment across all platform-signed Taku APKs and add a `sepolicy` check for `platform_app_36`).

#### P0-2. Boot-Race Abstract Socket Squatting on 3 Non-Early-Bound Sockets
- **Where:**
  - `@taku-account-token` (`system/assistant/broker/org/agentos/lab/TakuProxyRelay.java`)
  - `@taku-mirror` / `@taku-mirror-<key>` ([system/assistant/broker/org/agentos/lab/PhoneExecutionScreens.java](../../system/assistant/broker/org/agentos/lab/PhoneExecutionScreens.java#L99-L113))
  - `@taku-audio-engine` ([system/audio-engine/src/org/agentos/audio/AudioSocket.kt](../../system/audio-engine/src/org/agentos/audio/AudioSocket.kt#L13))
- **Finding:** Unlike `@taku-agent-account`, `@taku-agent-native`, and `@taku-audio-config` (which call `bindEarly()` before user unlock), these three abstract Unix sockets bind lazily. Because the abstract namespace has no filesystem permission boundary, an unprivileged app running before bind can pre-bind the socket name to cause a persistent local DoS. (Clients do validate `peerCredentials.uid`, preventing credential spoofing, so impact is DoS rather than direct exfiltration.)
- **Remediation:** Migrate all Taku IPC sockets from the abstract namespace (`Namespace.ABSTRACT`) to filesystem Unix domain sockets under `/data/local/agentos/runtime/` (mode `0750 system:system`, SELinux `taku_data_file`).

#### P0-3. Unprotected Loopback Proxy `127.0.0.1:7890` When `TAKU_PREINSTALL_PERSONAL_PROXY=true`
- **Where:** [image/runtime/start](../../image/runtime/start#L28-L45), [image/runtime/taku-netguard](../../image/runtime/taku-netguard#L11-L44)
- **Finding:** When a preinstalled system FlClash package (`com.follow.clash`) is present, `taku-runtime-start broker-setup` automatically writes `http://127.0.0.1:7890` to `/data/local/agentos/network-proxy`. `taku_broker`, Codex, and Magpie honor this proxy for outbound AI traffic, but `taku-netguard` does **not** restrict port `7890`. If FlClash is stopped or crashes, any third-party app with `INTERNET` permission can bind `127.0.0.1:7890` to blackhole or intercept proxy `CONNECT` metadata (SNI/destinations) and any plaintext HTTP requests.
- **Remediation:** Guard `127.0.0.1:7890` (or bind proxy egress to FlClash's UID / restrict `network-proxy` to authenticated local relays) when `TAKU_PREINSTALL_PERSONAL_PROXY=true`, and avoid preinstalling third-party proxy APKs in release builds.

#### P0-4. Physical / Evil-Maid Exposure While Bootloader Remains Unlocked
- **Where:** Device flashing & AVB key provisioning workflow
- **Finding:** With an unlocked bootloader (`ORANGE`), an attacker with brief physical USB access can run `fastboot boot` with a custom ramdisk to bypass the signed kernel/SELinux policy.
- **Remediation:** The AVB signing chain verified in `signed-img.zip` (`SHA256_RSA4096`, `flags=0`, unified root key covering all 12 partitions) already meets Android Verified Boot custom-key lock requirements. After `tokay` / `stallion` release-key soak testing and OTA verification, provision `avb_custom_key` and lock the bootloader (`YELLOW` verified boot state) for production devices.

### P1 — High-Priority Defense-in-Depth

#### P1-5. Codex LLM Worker & `system_app` Share Plaintext Secret Access (`taku_data_file`)
- **Where:** [image/sepolicy/taku_broker.te](../../image/sepolicy/taku_broker.te#L52), [image/sepolicy/taku_broker.te](../../image/sepolicy/taku_broker.te#L75-L76), `image/sepolicy/system_app.te` (removed and replaced by [taku_system_app.te](../../image/sepolicy/taku_system_app.te) + [seapp_contexts](../../image/sepolicy/seapp_contexts))
- **Finding:**
  1. `taku_broker` executes Codex (`codex-aarch64-unknown-linux-musl`) via `execute_no_trans`, so the LLM worker and its child tool processes run inside `u:r:taku_broker:s0` — the exact domain with read/write access to `taku_data_file` (where plaintext `0600` provider API keys, `auth.json`, and Magpie `web.key` reside). Indirect prompt injection leading to shell/file access can read those keys directly.
  2. `system_app.te` grants **every** `system_app` process full `create_dir_perms` / `create_file_perms` over `taku_data_file`, widening the blast radius to any compromised AOSP/Lineage `system_app`.
- **Remediation:** Split secrets into a dedicated SELinux file type (`taku_secret_file`) accessible only to `taku_broker` / `taku_magpie`; run Codex workers in a separate `taku_agent_worker` domain without `taku_secret_file` read access; restrict `taku_data_file` access to a dedicated app domain (via `seapp_contexts`) instead of broad `system_app`.

#### P1-6. `untrusted_app_all` Allowed Direct `connectto` to `taku_broker`
- **Where:** [image/sepolicy/taku_broker.te](../../image/sepolicy/taku_broker.te#L81), [system/assistant/broker/org/agentos/lab/NativeBridge.java](../../system/assistant/broker/org/agentos/lab/NativeBridge.java#L124-L174)
- **Finding:** Although `NativeBridge.readAuthorizedRequest()` rejects unauthorized third-party UIDs before reading payload bytes, allowing `untrusted_app_all` direct SELinux `connectto` lets any untrusted app flood the `accept()` queue and saturate the bounded `apps` thread pool (2 threads, queue depth 8).
- **Remediation:** Route third-party plugin requests exclusively through the Binder/ContentProvider gateway (`AppPermissionProvider` / `AgentOpenAccessProvider`) and remove `untrusted_app_all` from `taku_broker.te` `connectto` and `binder_call`.

#### P1-7. `taku-netguard` IPv6 Fail-Open & Unauthenticated Loopback `magpie:3425`
- **Where:** [image/runtime/taku-netguard](../../image/runtime/taku-netguard#L47-L49), `adapters/magpie-runtime/magpie`
- **Finding:** `taku-netguard` logs and continues if `ip6tables-wrapper-1.0` fails (fail-open on IPv6 loopback `::1`). Separately, `magpie` on `127.0.0.1:3425` relies solely on UID iptables rules with no application-layer bearer token (unlike `TakuProxyRelay` on `3426`, which enforces a 256-bit random token).
- **Remediation:** Fail closed on IPv6 guard setup (or verify `magpie` binds strictly to IPv4 `127.0.0.1` and never dual-stack `[::]`), and add an application-layer per-boot bearer token on `magpie:3425` shared via `0600 system:system` file.

#### P1-8. Untrusted Third-Party App Labels Passed Into `auto`-Mode Gatekeeper Prompt
- **Where:** [system/assistant/broker/org/agentos/lab/AppPermissionPolicy.java](../../system/assistant/broker/org/agentos/lab/AppPermissionPolicy.java#L673-L698)
- **Finding:** In `auto` permission mode, the policy gatekeeper passes a third-party app's manifest `android:label` into the LLM evaluation payload when deciding `taku.control` / `memory.read` grants. A malicious APK can craft a prompt-injection string as its `android:label`.
- **Remediation:** Sanitize and strictly cap `android:label` (single line, stripped control characters, short length), clearly delimit untrusted metadata in the gatekeeper prompt, or disable LLM auto-granting for `taku.control` in hardened builds.

### P2 — Release Hygiene

#### P2-9. Production Branding, OTA Channel, Key Custody & `knownSigner` Audit
- **Where:**
  - [image/taku-core.mk](../../image/taku-core.mk#L62) (`ro.taku.image.channel=development`)
  - [image/taku.mk](../../image/taku.mk#L12) (`lineage.updater.uri=https://worker.taku.ai/os-update/v1/canary/{device}/{type}/{incr}`)
  - [system/assistant/AndroidManifest.xml](../../system/assistant/AndroidManifest.xml#L3), [system/assistant/res/values/ime_replies.xml](../../system/assistant/res/values/ime_replies.xml#L3), [system/inputmethod/rom-input-lock.json](../../system/inputmethod/rom-input-lock.json#L10)
- **Findings & Actions:**
  1. Replace `ro.taku.image.channel=development` and the `canary` OTA URL with release-channel settings when cutting production builds.
  2. Audit `ro.lineage.*` / `UNOFFICIAL` build properties if reducing custom-ROM fingerprint signals in strict environment detectors is desired.
  3. Move release signing keys (`releasekey`, `platform`, `apex/*`, `avb.pem`) off build-VM local disks into offline/HSM/KMS-backed custody before shipping public builds.
  4. Confirm the `knownSigner` certificate SHA-256 (`2052b7ae36605273c880885288dc6c09e1511d2d10d40539af891e2ffcd61c3c`) pinned for `TakuInputMethod.apk` (`IME_REPLIES`) is backed by a controlled release keystore rather than a developer debug keystore.
  5. Rebuild and re-pin `TakuAgent.apk` in [image/runtime-assets.lock.json](../../image/runtime-assets.lock.json) after merging the `HomeAssistantProvider` / `HomeFeedProvider` / `session.ts` changes before cutting the next ROM release.
