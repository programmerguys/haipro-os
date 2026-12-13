# Installed LiveOS base

The opt-in ARM64 development build carries a source workspace, a pinned compiler, a link table and the matching split JS bundle. An Agent can prepare that environment on the device before an owner's first source edit. The model runtime, model credentials and target-specific behavior are outside this package.

The [execution contract](../HOT_RELOAD_EXECUTION_CONTRACT.md) governs admission and acceptance. A developer build uses the existing public AOSP development signing material. Do not deploy it as production firmware or install it over the owner's current Agent APK to test a new base. Replacing that APK can invalidate existing hot slots.

## Build on a clean checkout

Use the same JDK, Android SDK and installed dependencies as [the Android development loop](../developer-loop.md). The command below generates the ordinary Gradle Release build, then assembles an isolated candidate. Keep the JS and native checkout unchanged during the build.

```sh
cd system/agent-app
TAKU_LIVEOS_BASE=1 npm run build:android
TAKU_LIVEOS_TEST_APK="$PWD/out/liveos/TakuAgent.apk" python3 -B scripts/build-liveos-base.test.py
cd ../..
bash system/assistant/build.sh
bash system/assistant/test-livebase-host.sh system/agent-app/out/liveos/TakuAgent.apk
HAIPRO_REAL_BASE_APK="$PWD/system/agent-app/out/liveos/TakuAgent.apk" bash system/assistant/test-liveos-liveui-host.sh
```

The Agent APK is `system/agent-app/out/liveos/TakuAgent.apk`. The ordinary `out/TakuAgent.apk` path remains separate. Repacking with `TAKU_LIVEOS_BASE=1 npm run build:android -- --repack-liveos-base` requires an exact match of the prior source fingerprint and unsigned Gradle build. The candidate directory is published only after alignment, signature and content verification. A regular build has no new trust anchor or automatic activation.

## How first use works

1. The packaging script normalizes the two kit archives before deriving a factory ID. A change to HBC, editable TS/TSX, the resolver, the compiler or the link table changes that ID. It verifies the four assets against `assets/liveos-base/base.json`. The final APK signature covers every asset. The original `index.android.bundle` remains the built-in fallback.
2. The read-only trust asset can delegate a single on-device signer to the fixed Assistant authority. The host checks the pinned package certificate, Android platform signature, permission, system UID, foreground owner, unlocked state, base ID and public-key format. A changed identity or timeout cannot install a late key. Only the Broker creates and retains the device private key. No caller-provided path, key, binder identity or manifest is accepted.
3. For a requested source edit, the trusted owner Agent can invoke `liveui/bootstrap` with an empty object. Assistant identifies the installed package from PackageManager, checks host state and passes the package identity over the existing system runtime channel. The underlying operation is restricted to the system service. The Broker validates the archive in a private temporary directory and reuses the existing kit verifiers.
4. A clean built-in host can receive the complete device-signed split through the regular inbox. The installer refuses an unrelated pending operation, a competing publisher, an existing incompatible kit or a rescue lock. An interrupted transfer can reuse only the same verified layers. The ordinary signature, rollback floor, quarantine, A/B, trial and foreground frame checks remain in force.
5. After the exact base commits, the Broker installs the linker and publishes the source workspace. A private installation intent lets a retry recover an exact initial source tree without overwriting an owner's draft. A changed manifest, link table or unowned workspace is a conflict. A fresh host read must confirm the same running build, trusted key, delivered launch, commit and automatic-cut readiness. If the Broker has restarted, re-running bootstrap can restore the in-memory trust confirmation without rolling back an active compatible overlay.

See [on-device commands and failure handling](../../system/assistant/assets/skills/haipro-live-os/references/liveui.md#prepare-the-installed-base). The on-device source path remains usable independently of the task editor. A package with no offline base uses the previous [paired deployment](liveui.md#deploy-mac-once-per-base).

## Isolated regression exercise

Use an empty English-language ARM64 test AVD with hardware GPU, no audio, the matching Assistant and Agent installed, a running matching Broker and a working Open Access provider. Do not copy a user's account or use an existing conversation. Pass the exact serial and AVD name. The following example used an isolated AOSP API 37 AVD with root adbd and SELinux enforcing.

```sh
python3 -B flavors/haipro/liveos/acceptance/factory-cycle.py \
  --serial emulator-5674 --avd LiveBase_Fresh --out out/dev1/cold/one
```

This exercise temporarily changes an existing quick-start button to put a UTC date into the composer. It checks a pristine workspace, exact source hashes, the one-module preview, receipt, host identity, active build, real UI action, no submitted task, source undo and the preserved unsent draft. A failure leaves the AVD available for diagnosis. Use a new output directory. For the late-Broker test, add `--stop-for-boot`, fully stop and start the same AVD with its data intact, allow the app process to start before the Broker, then start the same Broker and rerun with the same output directory and `--resume`. The script checks for a new boot and does not force a process restart during that path.

For a storage interruption test on a disposable AVD, stabilize the original APK and Broker installation before the first bootstrap. Do not run `sync` after bootstrap or after editing. A cold power-off may expose Android package installation issues separately from the LiveOS workspace. Keep a copy of the logs. If the stored tools are damaged, see [verified tool recovery](../../system/assistant/assets/skills/haipro-live-os/references/liveui.md#repair-after-interrupted-storage). Never treat an empty workspace file as proof of damage. The recovery command restores immutable copies only.

The exercise uses scripted source and synthetic test text. It cannot count as an independent natural-language trial, a physical-device performance distribution or proof of ROM boot integration.
