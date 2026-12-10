# FM-6B · Mac Agent fleet widget and the Mac approval round trip

Branch `feat/fusion-fm6b-mac-fleet`, rebased on `origin/main` @ `bd5e4b0a` (FM-0, FM-C1, FM-4, FM-2 merged). Author: Claude Opus 5.5
(implementation sub-agent). Not merged by its author (gate G2): it waits for the three independent QA passes below.
Contract: `.tmp-verify/fable52-fusion-mode-engineering-spec.md` §3.8; reference frames `e3`, `e4`.

## What landed

**Mac bridge** (`flavors/haipro/bridge/`)

- `haipro_native_runner.py`: `acpPermission: "ask"`. A permission request becomes a pending ask (a `status` event
  `{phase: "permission", decision: "pending", askId, title, options, timeoutMs, detail?}`) and waits for
  `AcpParser.answer(askId, optionId)` or `expire()` (10 min, answered exactly as `reject` answers it). Exactly one of
  answer / expire / turn end wins each ask (`outcome()` says which). Outbox writes are now locked
  (`send` / `take_outbox`): the answer arrives on another thread than the reader.
- `haipro-node-bridge.py`: task `delegate.answer {taskId, askId, optionId}` (idempotent per `askId`), the signed
  `delegate.question` event on the `delegate.result` channel (`dlq-<taskId>-<askId>`) and its resolution
  (`dlq-<taskId>-<askId>-done`, `resolved: true`), the timeout watchdog, T3 threads waiting in T3 as unanswerable
  questions, `runners` validation of `"ask"`, `/health` `delegate.asks`. README §1e and the protocol table.

**Broker** (`system/assistant/broker/org/agentos/lab/`)

- `RemoteDelegateManager.java` (owned by this PR): `onRemoteEvent` takes `delegate.question`; the record keeps
  `asks` (oldest first, at most 4) and `ask` (the first, what FM-1's adapter reads); package method
  `answer(taskId, askId, optionId)` sends the signed `delegate.answer`; asks are dropped on resolution, answer,
  deadline (`tick`), result (`apply`) and a new turn (`send`); questions of another machine, a closed turn or an
  older turn are ignored; `addListener` hears every saved change; `fleet(now)` and `readyProviders(nodeId)` feed
  the widget. No new action.
- `FusionFleetActions.java`: the `fleet` group. Registers the feed's `fleet` section, republishes on delegate
  changes, phone task changes and online-dot flips (30 s re-check, touch only on change), registers the
  `delegate.answer` hook for FM-1, serves `fusion/fleet/status` and `fusion/fleet/handoff`.
- `FusionFleetView.java`: the section (roster in node-config order → open / waiting counts → the phone's row → the
  latest completed run within a day).

**Home** (`home/fusion/fleet/`, `res/*/fusion_fleet_*`)

- `FleetPart.kt`: installs the Agent port `fleet`, chains `FusionSeams.homeIntent`, follows `FusionHost.feed` and
  redraws only when the fleet section or `counts.needs` changes (plus the "N 分钟前" bucket edges), enables the
  widget component once a Mac is configured.
- `FleetWidgetProvider.kt`: standard `AppWidgetProvider`; first drawing and resizes on a worker (`goAsync`).
- `FleetRemoteViews.kt`: `FleetModel` (pure), `FleetTime`, `FleetDigits` (dot-matrix number bitmaps), the
  RemoteViews with FusionTokens light/dark pairs (switched by the launcher from Android 12).
- `FleetIntents.kt`: the tap → HomeActivity extra → `HomeRequest.MinusOne(tab = null, expandStrip = true)`.
- Layout `fusion_fleet_widget.xml` (six fixed machine slots), drawables, strings (en + zh), widget XML.

**Docs and tools**: skill `references/fleet.md`, `demo/fm6b-fleet.sh`, this page.

## Choices the contract left open

1. **The phone is only offered once-scoped choices**: `allow_once` and `reject_once` (else `reject_always`).
   `allow_always` is never offered; a request without `allow_once` is rejected at once, as `reject` does today.
2. **Resolution on the same topic.** The contract names `delegate.question` only. Without a "gone" signal a card
   would stay after the Mac timed out or the owner answered in T3, so the bridge also sends
   `{askId, resolved: true, outcome: answered|expired|resolved}`. The phone also drops a permission ask at its own
   deadline (receive time + `timeoutMs` + 60 s), in case that event never comes (Mac asleep).
3. **T3 "needs".** A T3 thread with a pending request sends a question with `kind: "t3"`, `answerable: false`, no
   options, and `text` = the thread's newest assistant message (usually the question itself, verbatim). FM-1 maps it
   to "在 T3 里等你回答" with a "查看" button. `delegate.answer` refuses it (`ASK_NOT_ANSWERABLE`).
4. **Refusal codes.** Bridge: `ASK_NOT_FOUND` 404 (also after a bridge restart), `ASK_EXPIRED` / `ASK_ENDED` /
   `ASK_NOT_ANSWERABLE` 409, `ASK_OPTION_INVALID`. Phone: `DELEGATE_ASK_GONE[:<bridge code>]` drops the ask,
   `DELEGATE_ANSWER_UNSUPPORTED` (node config or bridge lacks `delegate.answer`) becomes `FUSION_ANSWER_UNSUPPORTED`
   at the hook; transport errors (`REMOTE_NODE_UNREACHABLE`, `CONNECT_*`) keep the ask so the owner can retry.
5. **Config guard.** A bridge whose runners use `ask` refuses to start without `delegate.answer` in `--tasks`
   (`DELEGATE_ANSWER_REQUIRED`): otherwise every request would silently wait 10 minutes.
6. **The phone's row** is `{id: "phone", label: "Phone", agents: ["Taku"]}`; the widget writes "本机 / This phone".
   Its `running` is the broker's open task queue (`TaskBroker.QUEUE`, looked up by name so no shared compile list
   changes, contract §3.0 rule 3); its `needs` is 0 (the header uses `counts.needs` when FM-1 publishes it).
7. **Online** = a background pull within three periods (≥ 3 min) decides, ok or not; else a live Connect session or
   contact about a run in the last 5 min; else offline. A Mac without `pollSeconds` and without a recent run reads
   offline: the phone has not heard from it.
8. **Agents** = the providers the Mac last reported ready (`capabilities.list` cache), else the providers seen
   running there, newest first, at most 4.
9. **Latest** = the newest *completed* run within a day (the check mark means success; a failure is not shown there).
10. **Six fixed row slots** instead of `RemoteViews.addView`: FM-0's R1 scan flags any `addView(` under `fusion/`
    (it cannot tell RemoteViews from WindowManager), and `ALLOWED` is FM-0's to change. With more machines than fit,
    the ones that wait, then run, then are online are kept, in their usual order.
11. **Numbers**: the APK ships no Doto (FM-0b), and RemoteViews cannot set font axes anyway, so the number cell is a
    bitmap of 5 × 7 square dots read dot by dot from frame e3 (pitch 24/10.5 dp, cell 3 / 7 / 2 dp padding, LCD
    texture 0.95 dp dots every 4.5 dp), white masks tinted per theme. This matches the frame more closely than the
    contract's text fallback (Space Grotesk 400 + `tnum`).
12. **Fonts**: the widget uses the system `sans-serif` / `sans-serif-medium` (Hanken Grotesk and Noto Sans SC are
    JS assets, not Android font resources). Sizes and weights follow `fleet.*` type tokens.
13. **Redraws**: on fleet / `counts.needs` change only, plus one redraw when the relative time text would change
    (minute edges in the first hour, then hourly). No animation.
14. **Component state**: enabled once a Mac is configured; set back to the manifest default (disabled) only when no
    Mac is left *and* no widget is placed (disabling would remove a placed widget).
15. **Hand-off attachments**: `{kind: link|text|file}`, ≤ 8, written as a list under the prompt (a Mac cannot open
    the phone's files: a file goes by name). Title = the prompt's first line without leading dashes (the bridge
    refuses titles that read as options).

## Outside this PR's files

None. (FM-0's `FusionHostTest` asserted that no part class exists in the APK; FM-4 (#162) already made that case
resolve through an empty map, which FM-6B's `fleet.FleetPart` needs too.)

## Notes for FM-0 / the contract

- `FusionFeedReader.start()` reads `feed.json` on the caller's thread; `FusionHost.install` calls it on the main
  thread at process start. With FM-6B the reader always starts (a part is now in the APK). The file is small.
- `FusionHost.feed` is read at call time: a part that subscribes inside `install` gets the idle flow forever (the
  reader starts after the parts). FleetPart posts its subscription to the main looper.
- R1's `addView` token also matches `RemoteViews.addView` (see choice 10).

## Local DoD (2026-12-10, macOS, JDK 17)

| Check | Result |
| --- | --- |
| `python3 -m unittest flavors/haipro/tests/test_fusion_delegate_question.py` | 13 tests OK: parser (park, once-scoped options, first answer wins, timeout = reject, nothing to ask, turn end), config guard, real ACP child process round trips (question → answer → turn continues; reject; timeout; two asks in one turn, two in flight answered out of order; cancelled turn; bridge restart → `ASK_NOT_FOUND`), signed pull verified like `delegate.result`, T3 waiting |
| Existing bridge suites (`test_node_bridge*.py`, 7 files) | 125 tests OK |
| `bash system/assistant/test-fusion-fleet-host.sh` | android.jar pass (`-Xlint:all -Werror` on the fleet classes) + 76 checks: roster and counts, online by contact / pull / failed pull, agents, ask recording / replay / foreign / malformed / stale turn / T3, answer hook (signed call, once per ask, unreachable keeps the ask, `ASK_EXPIRED` drops it, unsupported bridge and node config), resolution, result clears and late question ignored, deadline expiry, new turn, latest within a day, handoff bounds, no Mac, no HaiPro |
| `test-haipro-host.sh` (incl. `HaiproDelegateTest`), `test-fusion-core-host.sh`, `test-liveos-families-host.sh` | pass (unchanged) |
| `./gradlew :taku-home:testDebugUnitTest :taku-agent-bridge:testDebugUnitTest --max-workers=4` | pass on the rebased tree; taku-home 492 tests, taku-agent-bridge 376 (11 new in `FleetRemoteViewsTest`: e3 model, 0 / 1 / 3 machines, header count, malformed rows, long names, small sizes, time buckets, dot-matrix digits vs frame e3, the tap's request, layout slots and remotable classes) |
| `npm run check:fusion` | tokens match, 19/19 fixtures, red lines: 0 violations |
| `python3 scripts/check_structure.py` | pass |
| `python3 -m unittest discover -s flavors/haipro/tests` | 565 tests: 7 failures + 1 error, the same eight on untouched `origin/main` `53e5a213` (`test_apply_flavor` ×4: #158's flavor-check findings; `test_hotpush_wifi` ×3; `test_liveos_shell_guard` ×1) |
| `apply-flavor.py --check` | only the two findings already on `main` (#158's hot-patch fixture) |
| gitleaks on the branch | no leaks |

Not run: Pixel 9 + Mac mini (`demo/fm6b-fleet.sh`, contract DoD 1–6), by instruction. Answering from the phone also
needs FM-1's `fusion/task/answer` (it calls this PR's hook); until then device step 3 ends at the card.

## QA ① logic and concurrency

_Pending (Codex)._

## QA ② visual fidelity and restraint

_Pending (Fable 5.2): e3 / e4 light and dark._

## QA ③ Pixel 9 end to end

_Pending: `flavors/haipro/fusion/demo/fm6b-fleet.sh`, evidence in `evidence/fusion/FM-6B/`._
