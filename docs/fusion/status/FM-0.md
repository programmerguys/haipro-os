# FM-0 · Fusion seams (no behaviour change)

Branch `feat/fusion-fm0-seams`, from `origin/main` @ `4b7dc54f`. Author: Claude Opus 5.5 (implementation
sub-agent). Not merged by its author (gate G2): it waits for the three independent QA passes below.

## What landed

All shared-file edits of the contract's FM-0 list, plus the new files, except item 27:

- **Item 27 (Doto font) is split out as FM-0b**, as the contract allows. Until it lands, `metric.num` and
  `fleet.num` fall back to Space Grotesk 400 with `tnum` (contract §2.3); `spec/fusion/tokens.json` records the
  fallback family.
- Three shared files outside the list of 32 had to change for the listed seams to work end to end, and nothing
  else changed in them:
  - `TaskRequests.kt` copies `options.invocationFusion` into the task request. Without it, item 9's value never
    reaches item 6.
  - `ComposerInput.java` (broker) and `src/model/session.ts` render and parse the `selection` quote note. Without
    them, item 11/25's new kind would fail at the broker with `INVALID_ARGUMENT`.
- Contract tests that pin shared lists were updated where FM-0 changes the list:
  - `LiveOsFamiliesTest`: six families, 29 + 35 actions. Its script's leak check also covers `FusionActions`.
  - `NativeTurnSkillsTest`: the new built-in skill.
  - `LiveOsHostTest`: the third installer.
  - `LivePolicyActionsTest`: finds the IME port by id instead of position 0, because the `fusion.*` ports now sort
    first.
  - `stateCells.test.mjs`: the new `fusionPage` key.

  The `AssistantSession`, `SystemAssistantRoute`, `VoiceGesture` and `IslandHandoff` tests are unchanged and pass.

## Choices the contract left open

- `fusion/status` also accepts `boot`. When it differs from the running broker's boot, the call answers at once, so
  a reader holding the previous broker's seq does not wait out a 25 s poll after a restart. `fusion.feed.wait` does
  the same.
- The snapshot always carries `schema` next to `seq`, `at` and `boot`; the schema requires it.
- `FusionActions` loads a group class with a `(File)` or no-argument constructor. One class can serve several
  segments and is created once. A group that fails in its constructor or in `start` serves none of its segments.
- A fusion tool never shadows a built-in tool name, and at most 16 fusion tools are offered.
- `propose_field_text` counts as an observation in `NativeBridge` (no approval card, allowed in read-only
  conversations): it only proposes a draft.
- The `fusion` key of `assistInvocation receive` is dropped for a sensitive foreground, like the screenshot.
- `FusionHost.install` loads no part in FM-0 and then starts nothing: no observer, no thread, no window.
  `FusionInstaller` creates `files/fusion/`, which the broker waits for before delivering.
- `systemui.island.fusion.params` is registered with its defaults, but SystemUI has no host class for it until FM-C1.
  `IslandFusionTokens.kt` is generated only once FM-C1 creates it, because `system/island/src` goes into the island
  patch as is.
- The wheel layout's built-in table: anywhere that is not an app → `none` (only the two arcs), browsers → `web`, mail
  apps → `mail`, other apps → `base`.

## Local DoD

| Check | Result |
| --- | --- |
| `bash system/assistant/test-fusion-core-host.sh` (android.jar `-Werror` pass + JVM pass) | pass, 130 checks |
| `test-haipro-host.sh`, `test-native-routing-host.sh`, `test-native-turn-skills-host.sh`, `test-agent-view-routing-host.sh`, `test-proactive-events-host.sh`, `test-liveos-{families,evolve,hotpatch,policy-bus,turn-detach}-host.sh`, `test-phone-draft-host.sh`, `test-broker-notify-host.sh`, `test-agent-gateway-host.sh`, `test-matter-runtime-host.sh`, `test-builtin-skill-host.sh`, `flavors/haipro/apps/test-host.sh`, `flavors/haipro/connect/e2e/four_way.py` | all pass |
| `TAKU_KOTLINC=… bash system/assistant/build.sh` | see the PR description |
| `bash system/live-kernel/test.sh` (BuiltinsTest: 18 built-in ports) and `test-state.sh` | pass |
| `gen-builtins --check`, `npm run check:island`, `python3 tests/island-patches.test.py` | pass (island and recents patches regenerated; lockscreen patch does not embed the kernel and is unchanged) |
| `system/agent-app`: `npm test` | 1325 tests, 0 failed |
| `system/agent-app`: `npm run typecheck` | pass |
| `system/agent-app`: `eslint src` | clean (`npm run lint` still reports 10 `no-undef Buffer` errors in `scripts/build-evolve-kit*.cjs`, the same as on `main` @ `4b7dc54f`) |
| Gradle `:taku-home:testDebugUnitTest` | 405 tests, 0 failed |
| Gradle `:taku-agent-bridge:testDebugUnitTest` | 376 tests, 0 failed |
| `npm run check:fusion`, `npm run check:structure` | pass |
| `python3 -m unittest flavors/haipro/tests/test_fusion_cli.py flavors/haipro/tests/test_fusion_tokens.py flavors/haipro/tests/test_haipro_hot.py` | pass (the probe and audit-sheet tests are skipped on a Python without Pillow) |

## Device DoD (Pixel 9)

Not run by the author: the brief for this PR forbids touching the Pixel 9. QA ③ runs it: install the three
artifacts from one commit, record the before-baseline (side-key bar and screenshot chip, nav-bar hold arcs,
result card after leaving a conversation, background task notification, -1 chat), check that
`dumpsys package org.agentos.agent` shows the three Fusion components disabled, check that root can read
`fusion/status`, and check that `files/fusion/feed.json` exists with the directory's owner and label.

## QA

### ① Logic and concurrency

_pending_

### ② Visual fidelity and restraint

_pending_ (reference frames: [`../board/frames/INDEX.md`](../board/frames/INDEX.md))

### ③ Pixel 9 end to end

_pending_
