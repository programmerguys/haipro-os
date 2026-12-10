# FM-2 · Side-key in-place ask

Branch `feat/fusion-fm2-sidekey-inplace-qa`, from `origin/main` @ `53e5a213` (FM-0 merged). Author: Claude Opus 5.5
(implementation sub-agent). Not merged by its author (gate G2): it waits for the independent QA passes below.
Contract: `.tmp-verify/fable52-fusion-mode-engineering-spec.md` §2.7.4, §3.3; reference frames a1–a4.

## What landed

Broker (`system/assistant/broker/org/agentos/lab/`):

- `FusionSideKeyWatch`: one daemon thread per power-key input device (found by `KEY_POWER` in
  `/proc/bus/input/devices`, power-named devices first, at most 4) blocks on `read()` and keeps only `KEY_POWER`
  press / release. Unknown start reads as released. The device is never grabbed. When the last device fails, the
  watch is unavailable, the feed's `sidekey` section turns `null`, and nothing retries by itself.
- `FusionSideKeyActions` (group `sidekey`): `fusion/sidekey/state`, `fusion/sidekey/arm`, hook `sidekey.state`.
  Every edge publishes the feed at once (FusionFeed's `sidekey` fast path).

Home (`home/fusion/ask/`, loaded as `ask.AskPart`):

- `AskPart`: wires FM-0's seams: `assist`, `invocationExtra`, `overlayTarget`, `accessory`, `installAgent("ask")`.
- `AssistFactsReader`: reads the page's AssistStructure on a worker thread, iteratively, with at most 2048 nodes and
  96 levels. A page over either limit is incomplete, and its label says "Window screenshot".
- `AskTargets` / `RefLabels`: the invocation's `FusionTarget` (FM-3's field when `fieldResolver` names one, else
  the screen; or an entry part's intent target), one-shot per invocation; the label's two lines.
- `FusionRefTag` / `AskAccessory`: the label 8 dp above the bar, drawn outside the bar's clip (frame a2). Tokens:
  `Size.Ref`, `Type.ref*`, `glassStrong`, `shadowFloat`. Light only for now, like the bar under it (departure 9).
  A tap on the label stays on the label; the × has a 44 dp touch area around its 30 dp circle.
- `SideKeyHold`: a pure state machine for the 300 ms decision and the hold. If the key stops being readable while
  held, the release can no longer arrive, so the recording is cancelled like any other interruption and nothing is
  sent.
- `AnswerRule`: a pure function for card-action acknowledgement, short answers as hints, and the "do it in the
  background" offer.
- Resources `fusion_ask_strings.xml` (values, values-zh). Skill reference `haipro-fusion/references/ask.md`. Device
  script `flavors/haipro/fusion/demo/fm2-ask.sh`.

## Where this differs from the contract text, and why

1. **Hold to talk drives the bar's own dictation, not `session.open(EntryMode.Voice)` / `finishVoice()`.** Frame a2
   shows the waveform and live transcript inside the bar, with the quote label still above it. `open(Voice)` swaps
   the bar for the arc overlay, and its hold gesture expects a pointer heartbeat (`gesture.expired`, 3 s) that a
   side key never sends. So when the decision says "held", it calls `startDictation()`. On release it calls
   `stopDictation()`, waits for recognition (at most 10 s), then sends the bar's text once and closes the bar the
   way quick dispatch's send button does. This is still the existing voice state machine, not a new recording path.
   A failed recognition sends nothing, and the bar shows its own "not recognised".
2. **"Do it in the background" has no button on the island card yet.** The card's actions are built in
   `IslandPublisherService` (not an FM-2 file), and FM-0 left no seam there. The rule is implemented (offered after
   8 s, taken once per turn, then collapse plus `fusion/task/track`), and Agents can use it through
   `fusion/act {part: "ask", action: "background"}`. The GUI button needs a contract amendment: a seam for one
   extra island-card action, in FM-0b or FM-1.
3. **The label shows only once the gateway has kept this invocation's screenshot,** which is today's chip rule. A
   page that blocks assist has no screenshot at all (`SystemAssistantSession` drops it), so it shows no label
   instead of a "Window screenshot" label that would promise one. The broker only attaches `invocationFusion`
   together with the screenshot (FM-0 `AssistantInvocationCapture.reserve`). After ×, a message therefore carries
   neither.
4. **Card-action answers.** A card action is recognised from the session's state: the new pending text equals one
   of the previous reply's own suggestions, and no bar is open. `IslandActionReceiver` has no seam. Collapse and
   hint happen only while the notch (FM-1) is installed. Without it, `FusionNotch.hint` is a no-op, so the card
   stays exactly as today and no answer is hidden. A long answer stays behind the camera pill, one tap away. The
   facade has no lit-line call, so FM-1 decides any lit line from the feed.
5. **`sidekey` is `null` when unreadable** (the schema has no `available` field). `fusion/sidekey/arm` is defined
   here as "re-probe when unavailable, at most every 30 s", because the contract named the action without its
   meaning.
6. **One FM-0 test line.** `FusionHostTest.withNoPartInTheApkNothingLoadsAndNothingIsLogged` asserted that no
   part class exists in the APK. That stops being true with the first part, so the test now stands in an empty
   resolver; it means what it meant. Every FM-N part PR needs the same one-line change, and identical edits merge
   cleanly.
7. **The KEY bitmap is read as 64-bit longs** (the kernel's `%lx`, unpadded). Every arm64 phone uses 64-bit
   longs. `hasKey(…, 32)` exists for a 32-bit kernel.
8. **Window title.** Most app windows are titled `com.app/.Activity`. Such a technical title falls back to the first
   visible text of a view whose id contains `title`. This is checked in V8.
9. **The quote label is light in dark mode too.** The contract gives the label a dark theme (`FusionAppearance`,
   OverApp), but the ask bar it sits on (`TextComposer`) has only a light face today. A dark label on a light bar
   reads as two separate objects, so until the bar gets a dark face the label uses the light colours whatever the
   system theme. `RefTagColors.Dark` stays defined; `AskAccessory` switches back in one line, together with the bar.
10. **The keyboard stays up while holding to talk.** The bar opens in text mode with the keyboard up (a release
   before 300 ms just types). When the hold starts dictation, the composer keeps its focus and keeps the keyboard
   shown across dictation start and stop (its existing behaviour for the mic button); the text field is hidden
   and the waveform and live transcript take its place. The keyboard going away while listening does not close the
   bar. Frame a2 shows no keyboard; keeping it down needs a Composer seam to defer the IME (a contract amendment),
   so this stays until then. QA ③ should look at it on the device.

## Local DoD

| Check | Result |
| --- | --- |
| `bash system/assistant/test-fusion-sidekey-host.sh` (android.jar `-Werror` pass, API check, JVM pass) | pass, 76 checks (after the QA ①/② fixes) |
| `bash system/assistant/test-fusion-core-host.sh` | pass |
| `./gradlew --max-workers=4 :taku-home:testDebugUnitTest :taku-agent-bridge:testDebugUnitTest` (JDK 17) | taku-home 455 tests, 0 failed (45 new: SideKeyHoldTest 13, AnswerRuleTest 12, AskTargetsTest 12, AssistFactsReaderTest 8); taku-agent 376, 0 failed |
| `npm run check:fusion` | tokens match, 19/19 fixtures, red lines: 33 files, 0 violations |
| `python3 scripts/check_structure.py` | ok |

DoD coverage: `SideKeyHoldTest` covers released before the invocation, released 1 ms before the decision,
released after it, never released (60 s), screen off while deciding or holding, out-of-order and repeated edges,
a press from long ago, an unreadable key, `hold` off, and a second open of the same invocation.
`test-fusion-sidekey-host.sh` covers KEY_POWER only, device loss, re-arm, eight concurrent re-arms probing once,
stale readers and malformed bytes.
`AssistFactsReaderTest` covers several windows, WebView nodes, passwords, a blocked page, more than 2048 nodes and
a 10,000-deep chain. `AskTargetsTest` covers R1, R12 and the one-shot / × rules.

## Pixel 9 DoD

Not run in this round (the brief says not to touch the device). Order for QA ③: first V2
(`fm2-ask.sh v2`: device node and edge latency, target p95 ≤ 30 ms), then V8 (`fm2-ask.sh v8`), then items 2–6 of
contract §3.3. If V2 fails, set `fusion.sidekey.params.hold` to false in the built-in table and mark item 3
"blocked on FM-C2".

## QA

| Lane | Reviewer | Result |
| --- | --- | --- |
| ① logic and concurrency | Codex `gpt-6-luna` | 2 must-fix (concurrent re-arm, unreadable while held): fixed |
| ② visual and restraint (a1–a4) | Fable 5.2 | 4 must-fix (label in dark mode, 500 face, line height, tap-through / × area): fixed |
| ③ Pixel 9 | device lane | pending |
