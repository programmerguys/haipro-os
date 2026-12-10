# FM-1 · The notch's three states

Branch `feat/fusion-fm1-notch-tristate`, from `origin/main` @ `53e5a213` (FM-0 merged). Author: Claude Opus 5.5
(implementation sub-agent). Not merged by its author (gate G2): it waits for the three independent QA passes below.
The Pixel 9 round has not run: this task did not touch the phone.

## What landed

Contract §3.2 in its own files only (ownership table §3.0): broker `FusionTask*` / `FusionLedger`, Home
`home/fusion/notch/**`, Assistant `FusionTaskNotices*`, `fusion_notch_*` resources. No FM-0 shared file, no
`redline_scan.py` allow-list entry, and none of `IslandPublisherService.kt`, `AssistantSession.kt`,
`RemoteDelegateManager.java` or `TaskBroker.java`.

- **Broker group `task` / `notch` / `ledger`** (`FusionTaskActions`, loaded by name by FM-0's `FusionActions`):
  sections `tasks`, `counts`, `budget`; the 12 actions of the contract's table; hooks `task.ack`, `task.track`,
  `task.refresh` for later groups.
  - `FusionTasks`: the §1.3 mapping table, the snapshot order (needs, running, failed, done, stopped) and the 64 cap.
  - `FusionTaskSources`: phone task directories (proposals included), open phone questions, Mac delegates. The live
    hooks are injected functions.
  - `FusionTaskWiring` connects them to `NativeBridge`, `ProactiveEvents` and `HaiproControl`. It is loaded by name,
    so the host test compiles without the rest of the broker.
  - `FusionLedger` (`<haipro>/fusion-ledger.json`): the hourly budget (one stamp per task and kind), day counts,
    hidden tasks, answered asks, tracked tasks, acks.
- **Home part `notch.NotchPart`**: `FusionNotchReducer` is pure. `FusionNotchController` drives it on the main
  thread.
  - Windows: `FusionNotchWindow` holds the line and hint windows, added only through
    `FusionSurfaces.addLineView` / `addOverlayView` / `removeOverlayView`. It tries a trusted overlay first, else
    draws at 0.8.
  - Drawing: `FusionNotchView` draws the line (sweep, progress, solid and lit, the halo, the green and red flashes,
    the 200 ms fades, reduced motion) and the hint bar. `NotchGeometry` places them from the camera.
  - Island: `FusionIslandPayloads` (pure) and `FusionIslandPublisher` handle the needs card, the icon-only capsule
    and the reply card: id 2811, tag `taku-fusion:<task>`, expanded and collapsed by their own token.
  - The rest: `NotchContext` (in chat, locked, immersive, another card, busy), `NotchMemory` (the `fusion/notch`
    cell), `FusionActionReceiver` (card buttons, each press answered once), `NotchAgentPort` (Agent parity).
- **Seams used**: `FusionNotch.impl` (hints from other parts), `FusionSeams.reveal` and
  `FusionSeams.installAgent("notch", …)`.
- **Assistant `FusionTaskNotices`**: one notification per task on `taku_tasks` (IMPORTANCE_LOW, no badge, alerts
  once).
  - Content: titles say the state in words; tapping opens the task's conversation in TAKU.
  - Running: ongoing and never promoted.
  - Needs you: one "View" button that requires an unlock; the lock screen shows only the state word.
  - Stopped: the notification is removed. Only the newest three finished ones stay.
  - The old shared notification 42 is cancelled once. The wording lives in `FusionTaskNoticesText`.
- **Tools and docs**: `haipro fusion task …` (`fusion/cli/task.py`); `fusion/demo/fm1-notch.sh` (the device round,
  not run); the skill's `references/notch.md`; `spec/fusion/fixtures/island/` (six goldens).

One file outside the ownership table changed, test-only: FM-0's `FusionHostTest` case "with no part in the APK"
looked parts up in the real APK, so it failed as soon as any part shipped. It now simulates an empty APK
(`resolveTo(emptyMap())`). That is what it meant, and every later part PR would have hit the same failure.

## Choices the contract left open (to confirm in QA)

- **Phone questions have their own card already.** `ConversationQuestionCardsService` shows `ask_user` /
  `confirm_action` over other apps. A task waiting on one is published as `needs` (it is in the -1 strip, and
  `fusion/task/answer` answers it) with `hidden: true` while that card owns it, so the notch never shows a second
  card. Phone needs cards therefore come from `needs_user` tasks (sign-in and the like, view-only) and event
  proposals (approve / reject / later).
- **Background workspace tasks** are left out by the broker, which reads the Assistant's
  `files/background-screen-tasks.json` (the same record `BackgroundScreenTasks.ownsTask` reads).
- **`outsideChat` = the task has no conversation** (a probe, a Mac run without a local thread). A task with a
  thread shows its failure in that conversation, so outside the chat it flashes red and lights, as appendix B
  row 11 reads.
- **A result is news only if Home saw the task open, or it ended after this Home process started.** Without this, a
  Home restart would light every result of the last six hours. Each task lights once (`litOnce`, kept in the cell).
- **An ended task is judged once, on a visible screen.** On a dark or locked screen it waits, at most
  `doneDeferMaxMs`. "None" in the chat counts as seen: it does not light after leaving. A result that arrives while
  a card or hint is up is judged again afterwards.
- **An answered ask is not drawn again** while the broker catches up, so no solid line flickers between the tap
  and the next snapshot.
- **A closed needs card is not expanded again.** The task stays a solid line while it still asks; a new ask of the
  same task is a new card.
- **`reveal`** keeps today's card for a question. For a reply or a failure it is `Quiet` only when the admission
  table would light (or hint, or flash) that result. With the all-`none` breaker table, the card opens as before
  Fusion, so the breaker never loses a result.
- **Capsule and card timeout 600 s.** Home takes the capsule away at the 10 s deadline itself. A long timeout keeps
  an opened reply card from vanishing while the user reads it, and a restarted Home cancels any Fusion activity it
  did not restore.
- **Ack window.** The broker applies the default 15 s `ackWindowMs`; it cannot read Home's policy.
- **Hint cause** (R1): a hint from another part carries its own cause. An admission hint is
  `TaskFailureOutsideChat` (failures, plain) or `UserActionResult` (short answers, with the check mark).
- **Immersive** is the line window's insets (status bar hidden). While a running line is held back only by
  immersive, the empty window stays, so it can see the status bar come back. This needs checking on the device.

## QA round 1 fixes (Codex ①, Fable 5.2 ②, on eb7d2467)

- **One answer, durably** (Codex): `fusion/task/answer` claims the ask in the ledger (written to the store) *before*
  the source acts, and gives the claim back only if the source throws. A ledger write, the record or a refresh
  failing after delivery can no longer leave the ask open for a retry. `FusionActionReceiver` keeps the pressed asks
  in device-protected prefs (newest 64, `commit`), so a replayed PendingIntent after a process death is dropped
  before it reaches the broker. Proposal labels are cut to 80 like the text.
- **Policy flips take effect on what is up** (Codex, Fable M9): a window added under another `trustedOverlay` rule
  is taken down and added again under the new one; a lit line or an open card whose task the table now says `none`
  for goes at once (only `none`: `needsQuiet` never takes back an open card).
- **M1** the needs card's `primaryAction` and `tapAction` are always `open`; a body tap, the corner glyph or the
  accessibility click never answers. **M2** the reply card's chip is "view full reply", a view-only needs card's is
  "view". **M3** the island notification is private with a state-word public version; answer actions need an unlock.
- **M4** halo σ = 7 dp (Skia radius `(σ − 0.5) / 0.57735`), always brand, 26 % / 42 % by mode, 300 ms between.
  **M5** hint: ellipsized to the 320 dp bar, grows from the camera on `drawer`, leaves (text 160 ms, shape 224 ms;
  reduced 120 ms fades), 1 dp `rimDark` in Dark, FM-C1's check glyph (1.5 dp). **M6** `cut()` ends in "…".
  **M7** a display change that moves the camera takes the windows down and draws them again at the new camera.
- **M8** a lit line covered by a hint keeps its capsule and comes back for the rest of its time without a second
  flash; one pushed off by a needs card comes back the same way when the card goes (its capsule posted again,
  `resumed`). Neither counts as a second light. **M10** a running task's notification has no text repeating its
  title; an ended one without a message neither.
- Also: progress clamped to the track, reduced motion jumps progress, the flash crosses on `ease`.
- **Kept as designed** (刘海): a closed needs card leaves the untimed solid line, which is not touchable; the -1 page
  strip or the task notification continue it.

### Drawn by stock SystemUI (lane A cannot change)

- The assistant card never draws `title` (`IslandAssistantCard.kt:69-73`): no "where · who" band, no "Needs you".
- Every chip is drawn non-primary (`IslandAssistantCard.kt:90`): approve and reject look the same.
- A body tap always runs `tapAction ?: primaryAction`, so it opens TAKU (now always `open`); "only the corner opens
  the full conversation" is not possible on the stock card.
- Chips are 40 dp high, under the 44 dp minimum target.

## Not done here, and why

- **Hint on the island's smallest card when `fidelity` is `alpha80`** (§2.6): it depends on V1. The hint window
  draws at 0.8 meanwhile. If V1 comes back `alpha80`, this is a small follow-up in `FusionNotchController.render`.
- **The line window's 5 s / 30 s freshness check** (§5.2): the check would run on the same main thread whose stall
  it is meant to catch, so in-process it proves nothing. A stuck Home is left to the process watchdogs.
- **Needs card re-expansion** if SystemUI refuses the first expand (landscape, shade open): it retries 10 × 150 ms,
  then the notification remains. To be measured on the device.
- **Known interaction, not changed (the files are not FM-1's):** `SystemIslandBridge.presentation()` (the
  conversation island) matches any Taku assistant activity when its saved token is empty, which includes Fusion's.
  Possible effects, read from the code and not seen on a device: `IslandPublisherService.watchReveal` may count a
  pending reveal as shown early, and `AssistantSession.handoff` may read "card expanded" while Fusion's card is
  open. FM-1 never relies on either; it finds its own card by its own token. A fix belongs in those files
  (a later shared-file round).

## Local DoD

| Check | Result |
| --- | --- |
| `bash system/assistant/test-fusion-tasks-host.sh` (android.jar `-Werror` pass, JVM pass, snapshot vs schema, Assistant notices) | pass: FusionTasksTest 114 checks, snapshot matches `haipro.fusion-feed/1`, FusionTaskNoticesTest 15 (after QA round 1) |
| `bash system/assistant/test-fusion-island-payload-host.sh` (goldens through SystemUI's `IslandPayload.parse`) | pass: 6 goldens accepted from Taku Agent, `reserved_template` from a third party and an unsigned `org.agentos.agent` (18 checks) |
| `test-fusion-core-host.sh`, `test-liveos-families-host.sh`, `test-liveos-policy-bus-host.sh`, `test-broker-notify-host.sh`, `test-builtin-skill-host.sh`, `test-native-turn-skills-host.sh`, `test-haipro-host.sh`, `test-proactive-events-host.sh` | all pass (130, 525, all suites, 22, 137, 186, 47, 20 checks) |
| `bash system/assistant/build.sh` (Python 3.14 first on PATH, kotlinc 2.3.20) | broker jar + `AgentOSAssistant.apk`; Android API check: 0 references missing |
| Gradle `:taku-home:testDebugUnitTest` (`JAVA_HOME=openjdk@17`, `--max-workers=4`) | 492 tests, 0 failed after QA round 1 (first push: 448) |
| Gradle `:taku-agent-bridge:testDebugUnitTest` | 376 tests, 0 failed |
| `npm run check:fusion` | tokens match; 19/19 fixtures; red lines: 52 files, 0 violations |
| `python3 scripts/check_structure.py` | no errors |
| `python3 -m unittest flavors/haipro/tests/test_fusion_{cli,tokens,task_cli}.py` | 34 tests OK (2 skipped: Pillow) |
| `flavors/haipro/apply-flavor.py --check` | only the two findings `main` already has (#158's hot-patch fixtures) |

What the tests pin:

- **Reducer**: every rule of §1.4 and §2.7 at least once. Also: the deferral and its one-hour limit, the 30 s cap
  from first light, the restart round trip, the breaker table, and `reveal`. Under 100 000 random events, four
  invariants: R3 (a card only after a tap on that task's lit capsule; a needs card only for a task that asks), R4
  (at most one island post per step), each task lit once, and lit ≤ `litMaxMs` from first light.
- **Admission**: the built-in table against appendix B written out as code, over 23 040 input combinations (nine
  booleans × five kinds × three ages × three budgets). All seven outputs are reached.
- **Geometry**: the Pixel 9 hole (window, line, halo in px from the camera), a notch, no cutout, an off-centre hole,
  a pill, and hint clamping.
- **Payloads**: equal the goldens; only validator-known fields; ≤ 8 KiB; an icon-only capsule; the source's words
  verbatim (R11); a long reply cut to 1200 code points and ≤ 2000 chars.
- **Broker**: the §1.3 table row by row; an ask answered once; hidden survives updates and restarts; the budget
  survives a restart, the hour edge, midnight and a clock set back; probes and `clear`; a failing source left out;
  the poller sleeps with nothing open.

## Pixel 9 DoD

Not run (out of scope for this task). `flavors/haipro/fusion/demo/fm1-notch.sh` has the steps `v1 run needs done
hint breaker kill notices`; evidence goes to `evidence/fusion/FM-1/`. The result-to-lit latency comes from Home's
`FusionNotch` log line `lit <id> seq=… snapshotAt=… litAt=…`, and the script prints n, p50 and p95. V1 (trusted
overlay), V7 (icon-only capsule on 1.4.3) and V12 (question text) are decided there.

## Three-way QA

| Lane | Status |
| --- | --- |
| ① Logic and concurrency (Codex) | round 1 CHANGES_REQUESTED on eb7d2467; fixed (see above), re-check pending |
| ② Visual and restraint (Fable 5.2: frames `run needs done open a4`) | round 1 CHANGES_REQUESTED (M1–M10) on eb7d2467; fixed, re-check pending |
| ③ Pixel 9 | pending |
