# FM-6A · The hold wheel

Branch `feat/fusion-fm6a-arc-wheel`, from `origin/main` @ `83b4ba31` (FM-0 … FM-4 and FM-C1 merged). Author: Claude
Fable 5.2 (design sub-agent, visual and motion lead). Not merged by its author (gate G2): it waits for the three
independent QA passes below. Contract: `.tmp-verify/fable52-fusion-mode-engineering-spec.md` §3.7, visual §2.2, §2.4
(弧, 轮盘圆键), §2.5, red lines §2.8 (R1, R5, R9); reference frames e1 and e2 (`docs/fusion/board/frames/`).

It touches no FM-0 file and no other slice's file: every path below is new.

## What landed

Home (`home/fusion/wheel/`, FusionHost part `wheel.WheelPart`):

- `VoiceWheel`: the geometry and the hit test, pure. Five keys at radius 563.7 on the arcs' own circle (centre
  274.35 dp below the surface, 412 dp board scaled by width, bottom-anchored like `VoiceArcs`), 8.13° apart, 64 dp
  faces, 42 dp hit radius.
- `WheelLayouts`: reads `fusion.wheel.layout` and `fusion.wheel.params` into one hold's layout (name, five keys,
  default recommended item, wait). `none`, an unknown layout name or a key list that is not five distinct known keys
  all mean no wheel.
- `WheelHold` (`WheelController`): decides a gesture's wheel once, keeps it until the gesture ends, runs the
  recommendation clock. Main thread; state readable from any thread.
- `WheelRecommend`: the recommended slot as pure functions of the slot and the clock (R9).
- `WheelActions`: key → action → the one thing it does to the hold.
- `WheelZones` (`FusionSeams.holdZones`), `WheelOverlay` (`FusionSeams.holdOverlay`: session wiring, then
  `WheelKeys`, the drawing), `WheelStyle`, `WheelIcons`, `WheelPart` (install, the session host, the desktop check,
  the `wheel` Agent port).
- Resources: `res/values{,-zh}/fusion_wheel_strings.xml`.

Broker: `FusionWheelActions` (`fusion/wheel/recommend`): one typed choice question through `JevDecisionClient`;
answers a candidate or `item: null` with a reason.

Tools and docs: `demo/fm6a-wheel.sh`, skill reference `references/wheel.md`, this page, three off-device render
sheets under `evidence/fusion/FM-6A/render/`.

Tests: `VoiceWheelTest`, `WheelLayoutsTest`, `WheelRecommendTest`, `WheelActionsTest`, `WheelHoldTest` (58 JVM tests);
`system/assistant/test-fusion-wheel-host.sh` (62 checks).

## What the five keys do today

| Key | Release |
| --- | --- |
| `ask`, `shot` | `finishVoice()`: exactly a plain release. The message names this invocation; whether its screenshot rides is the gateway's rule (the composer's screenshot switch), which the wheel cannot override (open seam S1) |
| `rec` | revokes the recording, then sends the shown item's instruction (`总结这一页。` / `帮我写一条回复。` / `解释一下这一屏。`) plus what was said, once, naming this invocation |
| `save`, `tr` | `cancelVoice()`, nothing sent, one notch line through FM-1's `FusionNotch.hint` (`这一屏还存不了` / `这一屏还翻译不了`): nothing hands the wheel this screen's pixels or text yet (open seams S0, S2, S3) |

So this PR delivers the surface, the gesture, the policy, the recommendation rule and Agent parity in full, and the
effect of two keys (`rec`; `ask` / `shot` as a named send). `save` and `tr` are honest stubs until the seams below
exist. That is the contract's own soft-dependency rule (§4.1), with one difference: FM-4 is merged and they still
cannot work, for the reasons in "Open seams".

## Choices the contract left open, and where I departed from its wording

1. **A key never answers where an arc does.** The contract says keys are tested first and that the two hit regions do
   not intersect. With its numbers they do: a 42 dp disc at 563.7 reaches in to 521.7, and the arcs answer out to
   531.7 on the device (32 dp half stroke + the 16 dp slop `moveHold` passes; the board prototype used 46). The session
   publishes the arcs' zone for every move whatever the seam answers, so in that 10 dp a key and an arc would both
   light and the release would run the key. `VoiceWheel.keyAt` therefore answers no key within the arcs' reach. The
   reach ends exactly at the keys' drawn edge (563.7 − 32 = 483.7 + 48), so a key keeps its whole face plus 10 dp at
   the sides and the top. `VoiceWheelTest` pins this against the real `VoiceArcs.zone` over 300 000 points. On top of
   that, `WheelActions.decide` gives a release to the arcs whenever the session's zone is not `None`.
2. **Neighbouring hit discs are split by nearest centre** (they overlap by 4 dp). The board prototype gave the
   overlap to the left key.
3. **The keys take the appearance of the veil, not of the system dark mode.** §2.1 lets surfaces over other apps
   follow the system. The wheel sits on the hold page's veil, which `VoiceHoldOverlay` draws in Home's theme (light
   only, K19); dark keys (white 10 %) on that veil would be invisible on every phone in dark mode. `WheelStyle`
   picks by the veil's luminance, so the keys turn dark the day the hold page does. Both palettes are in and tested.
4. **No vibration (R5).** The brief for this slice lists 触感反馈; the red line and its source scan forbid
   `performHapticFeedback` / `Vibrator` anywhere in Fusion. The finger's answer is visual: ink in 200 ms and 1.06 on
   the spring curve. If a tick on key change is wanted, it is an amendment to R5 and its scanner (FM-0 files), not a
   line in this slice.
5. **Which holds.** Only `gesture.source == "system"` (the navigation handle, or an Agent replaying it), and not a
   hold over a scanned menu (it already has a job).
6. **"Where am I" is only "is Taku's desktop on screen"**, from the app's own Activity callbacks (the desktop stays
   started under the translucent hold page; before the callbacks are registered the answer is the desktop, so the
   wheel stays away). Home has no permission to read the foreground package and no seam hands it the page, so
   `appClass`, `hasField` and `hasSelection` are left out of the table's inputs: every app gets `base`; `web` and
   `mail` are reachable only through `fusion/act layout` until S0.
7. **Recommended items**: `summary`, `reply`, `explain` (the two the built-in params name, plus one). An item a newer
   table names that this build cannot draw falls back to `summary`.
8. **The recommended key's send** uses `cancelVoice()` then `send(text)`, with `SystemInvocation.latest` put back
   for that one call. `beginCancelledVoice()` would keep the hold page up, but it does not cancel a recorder start
   that is still pending, which could open the microphone after the item was sent.
9. **Broker**: the answer field is `item` (the keys are `ask shot rec save tr`; what is recommended is what `rec`
   shows). Confidence below 0.6 is `unsure` → no recommendation. The request carries `waitMs` so the broker stops when
   the wheel stopped waiting; one request at a time. The typed decision needs a per-request authorization flag: the
   hold is that authorization (the gateway lets only the owner call `fusion/*`).
10. **No request without something to rank on, and a real hold asks for none yet.** With no page facts the model
    would be guessing, at the user's quota, so the slot shows its default. FM-2 (merged) does publish this
    invocation's app and window title in its Agent state, and the wheel could read them by part name. It does not:
    `assist` and what it reads are FM-2's (S0 is the seam), and a model call on every in-app hold should first
    be measured against the 400 ms wait (`fm6a-wheel.sh recommend`), or it spends quota on answers that arrive
    too late to show.
11. **Keys are hit-testable from the first move**, though drawn 120 ms after the arcs: a finger cannot travel 250 dp
    faster than they appear, and a key that showed late must not turn a release into a send.
12. **Captions** follow the user's font size up to 1.15 only (keys are 80 dp apart) and are English by default
    (`Ask screen`, `Screenshot`, `Save`, `Translate`), Chinese in `values-zh`.
13. **Not operable by a screen reader**: like the arcs' slide, the wheel needs a held finger. The hold page's
    existing Cancel / Keep talking accessibility actions are unchanged.

## Open seams (contract amendments I owe; all are shared files, so none is in this PR)

| # | Missing | Smallest change | Unblocks |
| --- | --- | --- | --- |
| S0 | The page under a navigation-handle hold never reaches the wheel through a seam. `FusionSeams.assist` is a single slot (FM-2's), and core's `AssistFacts` carries a character count, not text | core publishes the latest invocation's facts (package, app, title, first N code points of visible text, focused field, selection) on a flow in `FusionInvocation`, written by FM-2's reader | `appClass` → `web` / `mail`; real recommendations; the text for `tr` |
| S1 | A message cannot be told to carry its invocation's screenshot; only the global composer switch or the power-key grant attach it | `composer/submit` accepts `includeInvocationScreenshot: true` for a received capture of the named invocation (`AgentGatewayProtocol`, `ComposerState`, `HomeComposer.Request`, a parameter on the session's send) | `ask`, `shot` really force this screen |
| S2 | The invocation's capture lives in the Assistant APK; `fusion/saved/add {kind: "screen"}` needs a staged file | the gateway's `fusion` branch stages the named invocation's capture for `saved/add` (or `saved/add` accepts `invocationId`) | `save` |
| S3 | `FusionNotch` has `hint` only; a translation does not fit 24 characters | a reply-card entry on the facade (`ReplyCard` × `UserTouch` is already legal in R1), or reuse of FM-4's card | `tr` |

## Local DoD

| Check | Result |
| --- | --- |
| `./gradlew :taku-home:testDebugUnitTest :taku-agent-bridge:testDebugUnitTest --max-workers=4` (JDK 17) | pass: 623 + 376 tests, 0 failed; the five wheel classes are 58 of them |
| `VoiceWheelTest`: key centres = the board's `keyPos` (< 0.01 dp) and frame e2's anchors (≤ 0.1 dp, the board's own rounding); 3 × 100 000 random points equal an independent reference; no point answers both an arc and a key (3 × 100 000, real `VoiceArcs.zone`) | pass |
| `WheelRecommendTest` (R9): timeout, failure, late, unknown item → the five keys and the item equal the default table's, one for one; a recommendation runs nothing | pass |
| `WheelActionsTest`: each key ends the hold exactly once; Cancel and Keep talking win over every key | pass |
| `WheelLayoutsTest`: the built-in table over 324 combinations; circuit-breaker and broken tables | pass |
| `bash system/assistant/test-fusion-wheel-host.sh` (android.jar `-Xlint:all -Werror` pass, ART API check, JVM pass) | pass, 62 checks |
| `test-fusion-core-host.sh`, `test-liveos-families-host.sh`, `test-builtin-skill-host.sh`, `test-native-turn-skills-host.sh` | pass: 130, 525, 137, 186 checks |
| the whole broker source set compiled as `build.sh` does (pinned kotlinc 2.3.20) + `check-android-api.py` | compiles; 0 references missing |
| `npm run check:fusion` | tokens match; fixtures 19/19; red lines: 82 files, 0 violations (R1: no window, no Activity; R5: no sound, no vibration) |
| `python3 scripts/check_structure.py` | pass |
| `python3 -m unittest flavors/haipro/tests/test_fusion_*.py` | pass (52 tests, 2 skipped as on `main`) |
| `python3 flavors/haipro/apply-flavor.py --check` | the same 2 findings as `main` (#158's hotpatch fixture); none from this PR |
| Agent parity | `fusion/state` → `wheel`, `fusion/act {part: "wheel"}` (`layout`, `keys`, `recommend`), the `gesture/event` replay and `holdKey` are in `references/wheel.md` |

Not run: the full `system/assistant/build.sh` (APK + jar packaging) and `npm run verify`.

## Off-device render (for orientation; the audit of record is the device round)

`WheelKeys` was drawn on the JVM (Robolectric native graphics, 412 × 917 dp at 2.625, the app's two caption fonts, a
flat stand-in for the veil) with a local-only harness that is not part of the build, and compared with frame e2:

- Key boxes against the board frame: ≤ 0.76 dp (light), ≤ 0.38 dp (dark). Tolerance is 1 dp.
- Colours, render / board: face 253 / 253–254, selected face 27 / 27, dot `#FF5A1F` both, ring 241 / 241, icon ink
  50 / 51, caption ink 87 / 87 and 19 / 19 (selected). Dark: face 41 / 41, selected 242 / 242, icon 225 / 224,
  caption 169 / 169. Tolerance is 3 per channel.
- `evidence/fusion/FM-6A/render/`: `e2-light-board-over-render.png`, `e2-dark-board-over-render.png` (board on top),
  `motion-enter-select-leave.png` (entrance stagger, selection, exit).

It does not show the arcs, the waveform or the transcript: those are `VoiceHoldOverlay`'s (upstream art and layout),
unchanged by this PR, and differ from the board in known ways (the waveform is the 66 × 28 dp `VoiceEffectView`,
the column is centred rather than at 286 dp).

## Pixel 9 DoD

Not run: this lane does not touch the phone. `flavors/haipro/fusion/demo/fm6a-wheel.sh` covers items 1, 2, 4, 5 and
6 of §3.7 by replaying the hold through `gesture/event` (`hit`, `back` and `arcs` end with cancel and send nothing;
`release KEY` is one real release). Item 3 (real fingers) is manual. Item 4 measures `fusion/act recommend`, since a
real hold asks for no recommendation until S0. Item 6's `save` and `tr` halves wait for S0, S2 and S3.

## QA

- ① Logic and concurrency (Codex): pending.
- ② Visual fidelity and restraint (Fable 5.2, not this session): pending.
- ③ Pixel 9 end to end: pending.
