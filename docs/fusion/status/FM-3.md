# FM-3 · In-place write-back

Contract §3.4 (with §2.4 草稿气泡, §2.7.3, §2.8 R1 / R7; reference frames b1–b4). Branch
`feat/fusion-fm3-inplace-writeback`, from `main` `53e5a213` (FM-0). Not merged; waits for the three QA lanes.

The answer is a draft first; it reaches the other app's field only when the user taps 「插入」, and nothing ever
sends it.

## What landed

Broker (`system/assistant/broker/org/agentos/lab/`, groups `field` and `tools`, loaded by name):

- `FusionFieldActions`: `fusion/tools/list` offers `propose_field_text`; `fusion/tools/call` serves it only when
  the **running** task of the calling conversation has a request `invocationFusion` of type `field` with
  `writable: true` (≤ 10 min old, not a sensitive app), or when the conversation already has a live draft (the
  rewrite follow-up). The tool takes `{text}` only: extra arguments are refused, so the model (or page text) can
  never pick a target. Answers always carry `inserted: false, sent: false`.
  `fusion/field/get | insert | discard | probe | propose`. `insert` and `propose` are refused from an Agent turn
  (`FIELD_INSERT_USER_ONLY`, `FIELD_PROPOSE_TOOL_ONLY`); only the card's tap (gateway) or a root script writes.
  `insert` is asynchronous (the result lands in the feed), with an optional `waitMs ≤ 15000` for scripts.
- `FusionFieldDrafts`: states `proposed → inserting → inserted | failed`, `rewriting → superseded`, `parked`,
  `discarded`; one live draft per conversation (a newer proposal supersedes); exactly one insert per draft under
  any number of concurrent taps; parked drafts expire after `parkMinutes`, a rewrite with no successor in 30 s goes
  back to `proposed`, an untouched draft goes after 15 min; persisted in `HaiproStateFile("fusion-field")`; a
  restart mid-insert becomes `failed / FIELD_STATE_UNVERIFIED` (no retry, no rollback). Feed section `field`:
  `current`, `parked`, `last`, `foreground` (front package, watched at 1 Hz only while a draft is live or parked).
- `FusionFieldTarget`: the pure part — window selection (topmost foreign application window on display 0), the
  re-check (package, window title or header label, exactly one focused enabled non-password editable that takes
  paste or set text, ≤ 512 nodes), the splice at the cursor (selection replace, unknown cursor appends, surrogate
  pairs, combining marks and ZWJ sequences never split, `maxTextLength`), read-back, mode choice.
- `FusionFieldHelper`: the `app_process` child (`probe`, `insert`) under `PhoneTextInput.AUTOMATION_LOCK`, 12 s
  deadline. Paste at the cursor by borrowing the clipboard (same rules as `pasteWebText`: shared profiles, sensitive
  or non-plain clips are never borrowed; the clip is always given back), else set text + set selection; neither →
  the draft is left on the clipboard (`FIELD_COPIED`) unless the clipboard held something protected. Only
  `ACTION_PASTE`, `ACTION_SET_TEXT`, `ACTION_SET_SELECTION` (R7).
- After every proposal the broker probes the target once (field top, keyboard top, screen size) so the card knows
  where to sit; a probe that finds the target gone keeps the card from popping.

Home (`home/fusion/field/`, part `field.FieldPart`):

- `FieldEligibility` registers `FusionInvocation.fieldResolver`: `AssistFacts` → the `fusion.field.eligibility`
  inputs (input class and variation from the `InputType` bits, password variants, `idHint` search / url from the view
  id, sensitive app, blocked page, web editor) → `FusionTarget.Field(writable)` or null (excluded).
  `FieldSensitiveApps` mirrors the broker's list (a test fails on drift).
- `DraftController` (pure): pops only within 5 min of the invocation, with the target app in front and the probe
  not saying the field is gone (otherwise the draft parks and nothing appears); waits ≤ 1.5 s for the probe; one tap
  inserts once with `insertMode`; `inserting` (三点, both buttons off) → `inserted` (card leaves, notch hint
  「已插入 · 检查后再发送」 via `FusionNotch`, a no-op until FM-1) or `failed` (reason line, 「重试」); 「重写」
  replaces the text in place; leaves and parks on a 48 dp swipe, when the target app leaves the front, or after
  `idleDismissMs`; a parked draft comes back when the user invokes Taku in that app again.
- `DraftCard` (Compose, tokens from `FusionTokens`): 12 side inset, radius 24, padding 16, dashed inner frame (inset
  5, 1.5, radius 19, 4 / 4, `line2`), 8 dp brand dot, `draft.head / body / note`, `插入` on `inverse`, `重写` on
  `control`, 「不会替你发送」 in `text3`, `shadowFloat`, Light / Dark from `FusionAppearance` (over-app), the
  320 ms drawer rise and the 0.7× exit, reduced motion honoured.
- `DraftCardWindow`: `TYPE_SYSTEM_ALERT`, `NOT_FOCUSABLE`, touchable, sized to the card (plus 6 / 10 / 4 dp of shadow
  room, under the 12 dp gap), its bottom 12 dp above the higher of the field and the keyboard; falls back to
  `TYPE_APPLICATION_OVERLAY`, then to parking the draft. Added only through `FusionSurfaces.addOverlayView`
  (`DraftCard × UserActionResult`, R1).
- Agent parity: `fusion/state` → `{field: {card, window, current, parked, foreground}}`;
  `fusion/act {part: "field", action: rewrite | dismiss}`; `insert` is refused there too
  (`FIELD_INSERT_USER_ONLY`, `DraftController.agentEvent`).

Tools and docs: `haipro fusion field get|propose|insert|discard|probe|clear`; `fusion/demo/fm3-writeback.sh`;
skill `references/field.md`; strings `fusion_field_strings.xml` (en, zh).

## Deviations from the contract, and why

1. **The tool is always listed; the gate is at the call.** §3.4 says it appears only when the turn's field is
   writable, but FM-0's `fusion/tools/list` has no turn context (the FM-0 QA ② note). The call is refused with
   `FIELD_NO_WRITABLE_TARGET` and the description says so. Contract amendment owed (FM-0 §3.1 / FM-3 §3.4).
2. **Insert is the user's tap only.** §3.0 #10 asks for Agent parity on `insert`; b3's red line is 「不点不写」. An
   Agent turn calling `fusion/field/insert` gets `FIELD_INSERT_USER_ONLY`, and so does Home's
   `fusion/act {part: "field", action: "insert"}` (QA ② round 1 found it open). The only writers are the user's tap
   on the card and root scripts (`haipro fusion field insert`). Reads, rewrite and dismissal are at parity.
3. **Rewrite is a broker action.** 「重写」 calls `fusion/field/propose {rewrite: draftId}`, which queues the
   fixed follow-up 「把刚才的草稿换一种说法…」 in the draft's conversation the way `sessions/send` does; the
   follow-up turn may propose because the conversation has a live draft (it inherits that draft's target).
4. **"Target field lost focus for 5 s" is not watched.** Home has no cheap way to see another app's focus (no
   accessibility service, no new permission in FM-3). Insert re-checks focus anyway and fails with
   `FIELD_TARGET_CHANGED`; the card also leaves with the app and after 120 s idle.
5. **Window title at pop time is not checked**, only the front package (the broker's 1 Hz watch). The title is
   re-checked at insert time inside the helper.
6. **Layout numbers without a token**: `.draft p` margins 10 / 14, `.btn` 40 high and 18 per side, head gap 8, error
   line 4 above (DraftCard `DraftLayout`). tokens.json is FM-0's; adding them there is a follow-up.
7. **`FusionHostTest.withNoPartInTheApkNothingLoadsAndNothingIsLogged`** (an FM-0 test) assumed no part class is in
   the APK, so every part PR breaks it. One line stubs the resolver (`resolveTo(emptyMap())`). FM-1/2/4/5/6 need the
   same line: whichever merges first carries it.

## The real flow goes through FM-2

FM-3 turns facts into a field target; FM-2's `AskPart` (merged, #161) reads the AssistStructure, calls
`FusionInvocation.fieldResolver` (`AskTargets.facts`), puts the `Field` target in `FusionSeams.invocationExtra` and
draws 「可写回」 on the quote label. Without FM-2 no request carries a field target, so the model's tool is refused
and only the owner path (`haipro fusion field propose`, the demo script) shows a card. FM-2 must prefer the `Field` target over
`Screen` when the eligibility answers non-null (`FusionTarget` holds one target).

## Local DoD (2026-12-10, this worktree)

| Check | Result |
| --- | --- |
| `bash system/assistant/test-fusion-field-host.sh` | 115 checks passed (android.jar `-Xlint:all -Werror` pass, API check 0 missing) |
| `test-fusion-core-host.sh`, `test-native-turn-skills-host.sh`, `test-native-routing-host.sh`, `test-builtin-skill-host.sh`, `test-liveos-policy-bus-host.sh`, `test-liveos-families-host.sh`, `test-phone-draft-host.sh`, `test-agy-acp-host.sh`, `test-execution-screens-host.sh`, `test-system-ai-host.sh`, `test-session-stream-host.sh`, `test-workspace-return-host.sh`, `test-workspace-execution-host.sh`, `test-ride-review-host.sh`, `test-haipro-host.sh`, `test-broker-notify-host.sh` | all pass |
| `test-thread-activity-host.sh` | fails on `main` `53e5a213` too, with the same 100 errors (LivePolicy* without the live kernel on its classpath); none in FM-3 files |
| Gradle `:taku-home:testDebugUnitTest :taku-agent-bridge:testDebugUnitTest` (JDK 17, `--max-workers=4`) | 805 tests, 0 failed (FM-0: 786) |
| `python3 -m unittest test_fusion_field test_fusion_cli test_fusion_tokens` | 35 tests OK |
| `npm run check:fusion` | tokens match, 19/19 fixtures, red lines 0 violations (R7 scans `FusionFieldHelper.java`) |
| `python3 scripts/check_structure.py` | no errors |

## To verify on the Pixel 9 (QA ③)

V3 (the `TYPE_SYSTEM_ALERT` card is touchable and the other app keeps keyboard and cursor), V4 (paste vs set text
per app: 微信, 飞书, a browser textarea, 便签; Flutter / Compose / mini-program fields), V9 (tap → read-back p50 /
p95), plus: `threadId` of a native tool call equals the task request's `conversationId` (the tool gate relies on
it); the AssistStructure window title matches the accessibility window title (or a header label) in those apps,
else every insert fails `FIELD_TARGET_CHANGED`; the helper's `setuid(shell)` path connects UiAutomation on the
current ROM; the card's position against `probe`'s `fieldTop` / `imeTop`. Script: `flavors/haipro/fusion/demo/fm3-writeback.sh`.

## QA

### ① Logic and concurrency

Pending.

### ② Visual fidelity and restraint

Round 1 (head 22397c35): CHANGES_REQUESTED, three items, all fixed on the rebased branch:

1. **Swipe while inserting left the card displaced.** The pull is now `SwipeDown` (DraftCard): off while inserting
   (and sprung back if writing starts mid-pull), capped at 2 × 48 dp with a fade, and springs back whenever the
   card stays. The body scrolls only when it overflows, and a `nestedScroll` connection hands the rest of a
   downward drag (body at its top) to the pull, so a swipe on the text also puts the card away. A TalkBack custom
   action (`fusion_field_swipe`) does the same.
2. **The card did not follow the keyboard.** While the card is up, `Event.Ime` carries the keyboard height from two
   sources (the card window's IME insets, and `InputMethodManager`'s visible height on the 1 s tick, since a
   non-target window may not get IME insets); a change emits `Effect.Reanchor`, the runtime re-probes once 400 ms
   later (the keyboard settles), and the new anchor moves the window. Not while inserting (the helper holds the
   UiAutomation connection); the old reading is kept so the change still counts after a failed insert.
3. **`fusion/act … insert` bypassed 「不点不写」.** Removed: `DraftController.agentEvent` maps only `rewrite` and
   `dismiss`; `insert` answers `PERMISSION_DENIED` / `FIELD_INSERT_USER_ONLY`. `references/field.md` says so.

Also from the non-blocking list: no offscreen layer while fading (shadow and Dark rim no longer pop in at the end).
Device checks still open: whether the overlay gets IME insets at all, and whether the hidden visible-height call is
reachable on the current ROM (if neither is, the card stays where it popped, as before).

### ③ Pixel 9 end to end

Pending.
