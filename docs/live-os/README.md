# Live-OS

Start with the [current research direction](../../LIVEOS_VISION.md), [progress](../../LIVEOS_PROGRESS.md) and [reproducible experiments](../../LIVEOS_EXPERIMENTS.md). The release criteria are in [section 8 of the execution contract](../HOT_RELOAD_EXECUTION_CONTRACT.md#8-下一代-liveos-的实施与验收).

Live-OS extends hot reload from TakuAgent's JavaScript to the rest of the phone: system policy tables that take
effect in milliseconds, a warm-cut lane for SystemUI and Launcher3, state kept outside the code that gets swapped,
and an on-phone loop that lets the Agent change, sign and apply its own UI without a computer.

Rules (the owner's 2026-12-10 decision, no permission rings, reliability through rollback only) are in
[`HOT_RELOAD_EXECUTION_CONTRACT.md` §6](../HOT_RELOAD_EXECUTION_CONTRACT.md#6-live-os-扩展). Per-PR status
(merge SHA, QA record, raw device data) lives in [`status/`](status/README.md).

The [next-generation architecture and eight-PR implementation plan (中文)](next-generation.md)
documents the proposed scope against #196. See [integration results](status/next-integration.md) for
the tested subset, current device limits and pending release gates. Use the [installed command reference](../../system/assistant/assets/skills/haipro-live-os/references/livecap.md) for request formats.

For an ARM64 development build with offline source tools, see [installed base and on-device bootstrap](installed-base.md).

## Living OS (2026-12-12)

See [Feed and Panel generation and verification](feed-panels.md) for the shared visual defaults, independent surface behavior and state continuity checks.

The prefab Feed page, the Panel pages and the tabbed -1 page are removed. Every system surface (main desktop, lock
canvas, the control center, the four system tools, the -1 chat page) is React code under
`src/` that the Agent rewrites with `liveui/*`. Three primitives back it, all in `system/agent-app/src/liveshell/`:

- **Live data bus**: `liveDataStore.ts` + `useLiveData.ts` (JS), `TakuLiveData` (modules/taku-agent
  `liveshell/data/`), broker family `livedata/*` (`LiveDataActions.java`). Fast-changing values move without a
  compile; Home mirrors the feed provider's cards onto `feed.cards`.
- **Design guardrail**: `designTokens.ts` (surfaces, text, type ladder, 8 pt grid, radii, safe area, `themeFor`)
  and `TakuHomeBridge.setStatusBarStyle('light' | 'dark')` so a dark live desktop keeps readable status icons.
- **Island**: the camera-cutout Dynamic Island stays SystemUI's (`system/island`, `taku.island.v2` ongoing
  notifications; developer guide `docs/dynamic-island-developer.md`). The React Native band-window island of
  #192–#194 was removed: SystemUI's status bar window is layered above any app window, so a second island could
  only float below the status bar, never around the camera. `livingOs.test.mjs` keeps it out.
- **Live Lab** (`org.agentos.agent.livelab.LiveLabActivity`, launcher label "Live Lab"): an on-phone test bench that
  posts real `taku.island.v2` activities to SystemUI's island, opens every live host, writes test data to the bus and
  shows (and can revert) the live-surface opt-ins, with no computer or adb. Its section ⑤ plays a whole Proactive
  scene in one tap (NH968 departure, 25-minute focus) and clears it in one tap.
- **Live subpages** (`src/livehome/subpages/`): boards an agent adds beside the stock icon page, one swipe away
  (`registry.ts`, empty as shipped, so the desktop is the stock one; each board in its own error boundary). They take
  over what the retired Panel pages did, as ordinary hot-cut source: new files and the registry edit go live in one
  `liveui/apply`, and `liveui/undo` / `revert` take them away again.
- **Proactive scenes** (`livemorph/*`, `LiveMorphActions.java`): a scene (flight, focus, morning, evening, custom)
  becomes `morph.*` live data, SystemUI's camera-cutout island (an `am broadcast` to TakuAgent's DUMP-guarded
  `LiveMorphReceiver`, which posts a `taku.island.v2` activity) and, when asked, a `livemorph` ambient event; repeats
  inside the cooldown are throttled; morning/evening rules are off until the owner turns them on.

## Lanes

| Lane | Unit swapped | Write entry | Who rolls back | PRs |
| --- | --- | --- | --- | --- |
| Policy bus | one table (`haipro.policy/1`: FSM, params, decision) | `policy/put` → `LivePolicyBus` | `PolicyHost` inside each host process | A1, A2, A3 |
| Shell warm cut | SystemUI or Launcher3 APK, one process restart | `haipro live shell cut` / `shell/cut` → `guard.sh` | on-device `guard.sh` + boot guard | A4, B4 |
| State cells | nothing: state survives every other lane | `liveOsCall("state.*")` | trial-period write fencing | B1 |
| Broker turns | the broker process, turns keep running | — | journal cursor | B2 |
| On-phone hot patch | TakuAgent JS modules (overlay) | `hotpatch/apply` | `HotBundleWatchdog` | B3 |
| On-phone self-evolve from source | every TakuAgent screen's `.ts`/`.tsx` under `src/` (overlay), with a personal version history | `liveui/apply` → esbuild on the phone → `hotpatch/apply` | `HotBundleWatchdog`, `liveui/undo` | [liveui](liveui.md) |
| Live data bus | nothing: the values live surfaces show (`haipro.live-data/1` topics) | `livedata/set` → `files/live_data/bus.json`; in-app `liveData.set` | ttl expiry; `livedata/clear` | Living OS |
| Proactive scenes | nothing: `morph.*` topics + one SystemUI island activity | `livemorph/trigger` → `livedata/set` + `LiveMorphReceiver` | ttl expiry; `livemorph/clear` | Living OS |
| Evolve ledger | everything above, as one commit | `evolve/commit`, `undo`, `clean` | ledger + rescue tile | B4 |

## Seams (PR A0)

Every shared file was edited once, in A0; later PRs only add files.

| Side | Seam | How a later PR plugs in |
| --- | --- | --- |
| Broker | `LiveOsFamilies` (`system/assistant/broker/org/agentos/lab/`) | add `LivePolicyActions` / `ShellLaneActions` / `StateActions` / `HotPatchActions` / `EvolveActions` in the same package: package-private, `(File haiproDirectory)` constructor, implements `LiveOsFamilies.Family`. All 29 action names are already registered; an absent family answers `LIVE_FAMILY_UNAVAILABLE`. |
| Broker build | `system/assistant/build.sh` and the host scripts that compile `lab/*.java` also compile `system/live-kernel/java` | nothing to edit |
| Shared kernel | `system/live-kernel/java/com/haipro/live/` (pure Java) | add `policy/` (A1), `state/` (B1) |
| TakuAgent | `LiveOsHost` (`modules/taku-agent/.../bridge/liveos/`), started from `HotBundleRuntime.install` | add `liveos/policy/PolicyInstaller` (A2) or `liveos/state/StateInstaller` (B1); a Kotlin `object` or no-arg class implementing `LiveOsHost.Installer` that calls `LiveOsHost.register(name, handler)` |
| JS | `src/native/liveOs.ts` (pure), `src/native/liveOsInstall.ts` (the bound `liveOs` handle) | `liveOs.call("state.get", {...})` (in-memory handlers only) or `liveOs.callAsync(...)` |
| Host CLI | `haipro live TOOL ARGS` → `flavors/haipro/liveos/cli/TOOL.py` `main(argv)` | add `cli/policy.py`, `cli/shell.py`, … ; share `cli/_adb.py` |
| Hot router | `haipro ship --hot`: `shell_warm_cut` channel for `system/island/`, `system/lockscreen/`, `image/{island,lockscreen,recents,launcher}/`; `system/live-kernel/java` rides the Priv-App and broker tracks | A4's `cli/shell.py` defines `ship_backend(repo_root) -> "tree" \| "prebuilt" \| None`; until it answers, the channel blocks with exit code 3 exactly as before |
| Agent skill | `system/assistant/assets/skills/haipro-live-os/SKILL.md` (skeleton, not yet registered) | write `references/<family>.md`; the first PR that ships a working family registers the skill (`AgentSkills.BUILTINS` + `flavors/haipro/flavor.json`) |

## PR slices

| PR | Wave | Goal | Depends on | Branch |
| --- | --- | --- | --- | --- |
| A0 | A | seams (this table), no behaviour change | — | `feat/live-os-a0-seams` |
| A1 | A | policy kernel `haipro.policy/1` (pure Java) + ime-focus tables + replay | A0 | `feat/liveos-a1-policy-kernel` |
| A2 | A | table-driven `ImeFocusProxy` + three-act device demo | A0, A1 | `feat/liveos-a2-ime-focus-host` |
| A3 | A | broker `LivePolicyBus`: `policy/*`, host fan-out, acks, history, revert | A0, A1 | `feat/liveos-a3-policy-bus` |
| A4 | A | SystemUI / Launcher3 warm-cut lane + on-device guard + golden shell | A0 | `feat/liveos-a4-shell-lane` |
| B1 | B | `StateCells` + TakuAgent restore contract | A0 | `feat/liveos-b1-state-cells` |
| B2 | B | detached agent children + journal cursor: a broker restart keeps running turns | — | `feat/liveos-b2-turn-detach` |
| B3 | B | `OnDeviceHotPatchService`: resident micro-linker, device-key signer, evolve kit | A0 | `feat/liveos-b3-hotpatch` |
| B4 | B | evolve ledger + `shell/*` phone entry + native rescue tile | A3, B3, A4 (interfaces) | `feat/liveos-b4-evolve-ledger` |
| C1 | C | SystemUI / Launcher3 on policy slots and state cells (island, lock screen, recents) | A1, A3, A4, B1 | `feat/liveos-c1-shell-live-ready` |
