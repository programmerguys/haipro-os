# Fusion Mode (phone)

Fusion Mode puts Taku's work beside the app the user is in instead of in a chat: a 2 dp line under the camera
while work runs, a card only when something needs the user, a short lit line when it is done, and a few surfaces
the user calls up themselves (side key, text menu, share sheet, hold wheel). It is built as a chain of small PRs
on the Live-OS pipeline ([`docs/HOT_RELOAD_EXECUTION_CONTRACT.md`](../HOT_RELOAD_EXECUTION_CONTRACT.md) §6–§7):
FM-0 (this seam layer) first, then FM-1 … FM-6 and FM-C1 in parallel. Each PR writes its own status page under
[`status/`](status/README.md).

## Architecture in one paragraph

The broker owns the facts and is the single writer of one snapshot, `haipro.fusion-feed/1`
([`spec/fusion/feed.schema.json`](../../spec/fusion/feed.schema.json)). It answers it on `fusion/status` and
delivers it by rename to TakuAgent's `files/fusion/feed.json`. Home decides, with local context and the
`fusion.*` policy tables, what to draw (the notch line, cards, hints); the -1 page, the widget and the Agent read
the same snapshot. Behaviour lives in policy tables (hot swapped, reverted the same way): pushing a table with
empty rows and default `none` turns a Fusion behaviour off.

## The seams (FM-0)

FM-0 changes no behaviour. It edits every shared file once, so later Fusion PRs only add files or edit files
they own.

| Where | Seam | Who plugs in |
| --- | --- | --- |
| Broker `haipro` op | `fusion/*`, the sixth `LiveOsFamilies` family → `FusionActions`. It answers `fusion/status` itself (with no group: `schema`, `seq`, `at`, `boot` only). Other actions go to groups loaded by name: `task`/`notch`/`ledger` → `FusionTaskActions`, `sidekey` → `FusionSideKeyActions`, `field`/`tools` → `FusionFieldActions`, `saved`/`entry` → `FusionSavedActions`, `rules`/`apps` → `FusionPageActions`, `wheel` → `FusionWheelActions`, `fleet` → `FusionFleetActions`. A missing group answers `FUSION_GROUP_UNAVAILABLE`. Groups talk only through `FusionActions.hook` / `callHook`. | FM-1 … FM-6B |
| Broker | `FusionFeed`: sections, 50 ms coalescing (`sidekey` at once), long poll, delivery through the Live Policy Bus file transport, held until `files/fusion/` exists | all groups |
| Broker | `BroadcastNotifier.addTaskListener`: the one way to learn that a phone task changed | FM-1 |
| Broker | `PhoneNativeTools`: tools a fusion group lists (`fusion/tools/list`) are offered to the model and served by `fusion/tools/call`; never replacing a built-in. `NativeBridge`: `propose_field_text` needs no approval prompt (it only proposes a draft) | FM-3 |
| Broker | `HarnessEnvironment`: `invocationFusion` (the invocation's target, shape-checked) goes into the turn's environment as context, not instructions | FM-2 |
| Broker | `AgentSkills`: built-in skill `haipro-fusion` (`system/assistant/assets/skills/haipro-fusion/`) | each PR adds `references/<module>.md` |
| Assistant APK | gateway action `fusion` `{operation, args}` → `haipro` `fusion/<operation>`, owner only | JS, Home |
| Assistant APK | `assistInvocation receive` accepts an optional `fusion` object (≤ 2048 bytes) → `options.invocationFusion` | FM-2 |
| Assistant APK | `TaskNotificationReceiver` asks `FusionTaskNotices.handle` first (stub: false) | FM-1 |
| Assistant APK / broker / JS | quote kind `selection` (text selected in another app) | FM-4 |
| TakuAgent | `LiveOsHost` installer `FusionInstaller`: `fusion.feed.read`, `fusion.feed.wait`, `fusion.appearance`; it creates `files/fusion/` and starts Home's `FusionHost` | — |
| Home | `FusionHost` (parts loaded by name: `notch.NotchPart`, `ask.AskPart`, `field.FieldPart`, `entry.EntryPart`, `wheel.WheelPart`, `fleet.FleetPart`), `FusionSeams` (nine seams, unset by default, table in its KDoc; `agent` is keyed by part), `FusionSurfaces` (red line R1 matrix and the only window / Activity entry points: `addOverlayView`, `addLineView`, `removeOverlayView`, `startFusionActivity`), `FusionPolicy`, `FusionAppearance`, `FusionMotion`, `FusionNotch`, `FusionTarget`, `FusionInvocation`, `FusionSnapshot`, `FusionFeedReader`, `FusionTokens` (generated) | FM-1 … FM-6 |
| Home | provider methods `fusion/state`, `fusion/act` on `content://org.agentos.agent.home-assistant` (Agent parity; each part calls `FusionSeams.installAgent(<part>, port)`: `fusion/state` answers `{<part>: …}`, `fusion/act` goes to the port its `part` names; `UNAVAILABLE` until one is installed) | FM-1 … FM-6 |
| Home manifest | `FusionProcessTextActivity`, `FusionShareActivity`, `FleetWidgetProvider` (all disabled), `FusionActionReceiver` | FM-4, FM-6B, FM-1 |
| JS | `AgentAction` `fusion`; `ChatHost.chrome` (`full` / `bare`) and `topInset`; `src/fusion/{feed,actions,fusionPage,tokens}.ts`; the -1 page renders a registered Fusion page around the chat (none in FM-0) | FM-5 |
| Policy | ten ports in `spec/live-policy/builtins.json`: `fusion.notch.admission`, `fusion.notch.params`, `fusion.field.eligibility`, `fusion.field.params`, `fusion.entry.params`, `fusion.wheel.layout`, `fusion.wheel.params`, `fusion.sidekey.params`, `fusion.appearance.params`, `systemui.island.fusion.params` | each PR |
| State cells | `fusion.notch` (native), `fusion.page` (JS) in `spec/live-state/cells.json` | FM-1, FM-5 |
| Host tools | `haipro fusion TOOL` → `flavors/haipro/fusion/cli/TOOL.py` (`tokens gen [--check]`, `feed dump|watch|inject|check-fixtures`); `fusion/tools/{redline_scan,probe,audit_sheet}.py`; `fusion/demo/_lib.sh` | QA ② ③ |

## Design tokens

[`spec/fusion/tokens.json`](../../spec/fusion/tokens.json) is the only source of truth for colours, type, sizes,
curves and durations. `python3 -B flavors/haipro/fusion/cli/tokens.py gen` writes `FusionTokens.kt` and
`src/fusion/tokens.ts` (and SystemUI's `IslandFusionTokens.kt` once FM-C1 creates it); `gen --check` runs in
`npm run check:fusion`, so a hand edit fails the build. Behaviour numbers (20 s, 10 s, budgets) are policy, not
tokens. The reference frames QA ② compares against are in [`board/frames/`](board/frames/INDEX.md).

## Checks

- `npm run check:fusion` (part of `npm run verify`): token drift, the snapshot fixtures against the schema, the
  red-line source scan (R1 single window entry, R5 no sound or vibration, R6 no promotion while running, R7
  write-back never submits). Fixtures: `valid-*` pass the schema, `invalid-*` and `lenient-*` do not; readers
  (Home's `FusionSnapshot`, `src/fusion/feed.ts`) accept `valid-*` and `lenient-*` (unknown keys are ignored, so a
  broker / APK / JS overlay version skew never blanks a surface) and refuse `invalid-*`.
- `bash system/assistant/test-fusion-core-host.sh`: the family, groups, feed and delivery on the JVM.
- `python3 -m unittest flavors/haipro/tests/test_fusion_cli.py flavors/haipro/tests/test_fusion_tokens.py`.
- Gradle: `FusionHostTest`, `FusionSurfacesTest`, `FusionFeedReaderTest`, `FusionSeamsDefaultTest`,
  `FusionSeamsAgentTest` (`:taku-home`), `FusionInstallerTest` (`:taku-agent-bridge`); `npm test` in `system/agent-app` runs
  `src/fusion/*.test.mjs`.

## Rules for the PRs after FM-0

Shared files are edited only in FM-0. New broker classes go flat in `system/assistant/broker/org/agentos/lab/`
(`Fusion*`, loaded by name); Assistant classes flat in `system/assistant/src/org/agentos/assistant/`; Android
resources one file per PR (`fusion_<module>_*`); JS tests flat in `system/agent-app/src/fusion/*.test.mjs`; host
tests in their own `system/assistant/test-fusion-<name>-host.sh`. Everything a surface shows or does is reachable
by the Agent (the snapshot, `fusion/*`, `fusion/state` / `fusion/act`) and written into the skill.
