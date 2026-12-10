# FM-4 · Text-menu action bar, share card, saved store

Branch `feat/fusion-fm4-share-and-saved`, from `origin/main` @ `53e5a213` (FM-0 merged). Author: Claude Opus 5.5
(implementation sub-agent). Not merged by its author (gate G2): it waits for the three independent QA passes below.
Contract: `.tmp-verify/fable52-fusion-mode-engineering-spec.md` §3.5, visual §2.4 (选中动作条, 分享小卡), red lines §2.8;
reference frames c1–c4 (`docs/fusion/board/frames/`).

## What landed

Broker (`system/assistant/broker/org/agentos/lab/`, group `saved` + `entry`, loaded by name by `FusionActions`):

- `FusionSavedStore`: index `HaiproStateFile("fusion-saved")`, bodies `<haipro>/fusion-saved/<id>` (0600). Kinds
  `text link file image screen`. 2000 items / 25 MiB each / 512 MiB total; never drops old items. Files only from
  TakuAgent's `cache/fusion-share/` (absolute, normal, strictly below the root, no symlink below the root, regular
  file), copied in outside the lock, committed under it, staged copy removed. SHA-256 dedupe per kind. Orphan bodies
  and `.part` files swept at start; a damaged index is preserved aside by HaiproStateFile.
- `FusionSavedUnion`: Notebook's screenshots (`NotebookBridge.provider(user, "queryEntries", …)`, read only) merged
  newest first, `kind: "notebook"` with Notebook's own id and no private fields. Notebook is waited for ≤ 3 s; a
  failure or a timeout drops only its part and skips it for 30 s.
- `FusionEntryOneShot`: translate / explain through `AgyOneShot` (fresh tool-free session, nothing kept, never in
  `sessions/list`). Two at once (`ENTRY_BUSY`), cancel by `requestId`, 30 s timeout.
- `FusionSavedActions`: the group; feed section `saved {count, latestAt}`.

Home (`home/fusion/entry/`):

- `EntryPart` (FusionHost part `entry.EntryPart`): enables / disables the two FM-0 manifest components from
  `fusion.entry.params` (`processText`, `share`), re-checks the table's seq every 2 s on one thread (bursts converge
  on the last table), sweeps staging directories older than an hour, installs the `entry` Agent port.
- `FusionProcessTextActivity` + `SelectionBar`: the 42 dp bar (`#121212`, radius 21, 3 × 42 × 44, press circle 36 at
  white 14 %, top at 35 % of the screen, 5 dp from the right edge). The window is only the bar plus a shadow margin,
  `NOT_FOCUSABLE | NOT_TOUCH_MODAL | WATCH_OUTSIDE_TOUCH`: the app keeps its focus and keyboard. Closes on a touch
  outside, Back, 8 s idle, or leaving. Never `setResult`. 收藏 → `saved/add` + tick + hint; 翻译 → the card;
  问 Taku → quote (`kind: selection`, label 「<app> · 选中的文字」, plus 「· 已截到 2000 字」 past 2000) and the text entry.
- Translation card (`TranslationCard`): the notch's reply-card look (width screen − 16, radius 40, `#121212`, band 36,
  chips 40) at the top of the same window; 复制译文, 存入收藏, 展开 (only then does it become a draft: original and
  translation as the quote). 30 s idle. Three dots while it runs, drawn still when animations are off or scaled
  to 0; 1 dp `rimDark` in Dark. A failed 存入收藏 keeps the card and puts the reason (full / over 25 MB / other)
  under the chips for a retry.
- `FusionShareActivity` + `ShareCard` + `ShareIntake`: the half-height card (8 dp insets, radius 36, padding
  18 / 16 / 30, tray 44 / 12, field 48 / 24, destinations 14 below and 8 apart, 收藏 the only `inverse` button,
  「不填就是收藏」 at the right), scrim `scrim`. Streams copied at once into `cache/fusion-share/<uuid>/` (≤ 10, ≤ 25 MiB
  each, 10 s per stream, unreadable / too large / dropped counted on the card). Closing does nothing; the staged
  copies are removed when the card closes. The bottom 8 dp sits above `WindowInsets.tappableElement` only (gesture
  navigation: 8 dp from the edge, as c4; three-button: above the buttons); 1 dp `rimDark` in Dark. A failed
  destination keeps the card and its staged copies, the reason on the notice line (`SAVED_TOO_LARGE` has its own
  words), and a retry skips the items or composer steps that already went through.
- `EntryDestinations`: 收藏 (`saved/add`), 问 Taku (`composer/quote/set`, `composer/attach` with the staged file's
  descriptor, `composer/write` for the note, then `AssistantOverlayActivity` text mode via
  `FusionSurfaces.startFusionActivity(AskBar, UserSelectionMenu | UserShare)` with `FusionTarget.write`), 交给 Mac
  (`fleet/handoff`, drawn only when the feed's `fleet.ready`).
- `EntryAgent`: `fusion/state` → `entry {processText, share, open}`; `fusion/act {part: "entry"}` → `apply`,
  `dismiss`, bar actions, card destinations. Same code as the buttons.
- Resources: `res/values{,-zh}/fusion_entry_strings.xml`.

Tools and docs: `haipro fusion saved` (`fusion/cli/saved.py`), `demo/fm4-entry.sh`, skill references
`references/entry.md` and `references/saved.md`.

## Choices the contract left open, and where I departed from its wording

- **One-line feedback before FM-1.** `FusionNotch.hint` is a no-op until FM-1's NotchPart installs. So a save shows a
  tick for 420 ms on the surface it was made from (the bar's 收藏, the share card's 收藏, the translation card's
  存入收藏), then it goes. `SelectionBarRules.ownTick` reads `FusionNotch.state().installed`: once FM-1 is in, the
  tick gives way and the hint 「已存入收藏」 alone says it. No Toast, no notification.
- **The translation card is this Activity's window, not the island.** The contract says the result appears "on the
  notch as a reply card". FM-0 gives FM-4 only `FusionNotch.hint`, and the island publisher is FM-1's, so the card is
  drawn by FM-4 in the notch's look at the top of the screen (surface `SelectionBar`'s window, cause
  `UserSelectionMenu`, which R1 also allows for `ReplyCard`). When FM-1 lands, moving it to the island is a FM-1/FM-4
  follow-up.
- **Error codes.** One item over 25 MiB answers `SAVED_TOO_LARGE` (the contract names only `SAVED_FULL`); the count
  and total limits answer `SAVED_FULL`. Distinct codes let the card say which.
- **Notes ≤ 500 chars** (the contract gives no size). The index must stay under HaiproStateFile's 4 MiB; full text is in
  the body file. In the pathological case where nearly all 2000 items carry a maximal CJK note, the cap can refuse
  before 2000 items, also as `SAVED_FULL`.
- **Files to 问 Taku go through `composer/attach`** (a read-only descriptor of the staged copy). The contract says
  `composer/import`, which takes only text.
- **交给 Mac sends words only** (note + links / text). Files are not handed off until FM-6B defines attachments for
  `fleet/handoff`; with only files the button is not drawn.
- **Card idle 30 s** (补定: the board does not time the translation card).
- **Rotation.** The share card re-reads the intent after a rotation (same grant); the typed note is lost. The bar
  re-opens with the same selection.

## Shared-file touch (one, test only)

`src/test/.../fusion/FusionHostTest.kt` (FM-0's test) asserted "no part class is in the APK" against the real class
lookup. Any part PR makes that false (`entry.EntryPart` is the first). The test now resolves through an empty map, the
same intent without depending on what ships. FM-1, FM-2, FM-3, FM-6A/B will need the same one-line change; it is
identical text, so whichever merges first carries it. No FM-0 seam file, no `redline_scan.py` allow-list entry, no
manifest change.

## Local DoD (author's run, 2026-12-10)

| Check | Result |
| --- | --- |
| `bash system/assistant/test-fusion-saved-host.sh` (JDK 17; android.jar pass with `-Xlint:all -Werror` + API check) | 151 checks passed (QA round: one-shot permits released when a call is cancelled before it starts or repeats a requestId) |
| `./gradlew :taku-home:testDebugUnitTest :taku-agent-bridge:testDebugUnitTest --max-workers=4` | taku-home 436 tests, 0 failures after the QA round (taku-agent 376 at first push; new: EntryToggleTest 4, SelectionBarRulesTest 10, ShareIntakeTest 12) |
| `npm run check:fusion` | tokens match, 19/19 fixtures, red lines: 0 violations |
| `python3 scripts/check_structure.py` | ok |
| `python3 -m unittest flavors/haipro/tests/test_fusion_saved_cli.py flavors/haipro/tests/test_fusion_cli.py` (3.12 / 3.14) | 32 tests OK (2 skipped: Pillow, FM-0's) |
| `flavors/haipro/apply-flavor.py --check` | only the two pre-existing #158 hits (liveos-hotpatch fixtures); none from FM-4 |
| `TAKU_KOTLINC=… bash system/assistant/build.sh` | jar + `AgentOSAssistant.apk` built, API check 0 missing; the four broker classes are in `broker-classes.jar`, both references in the APK |

Not run here: the Pixel 9 round. Nothing was installed on a device.

## Pixel 9 DoD (`flavors/haipro/fusion/demo/fm4-entry.sh`) — open

`check`, `menu`, `share`, `toggle`, `cleanup` cover the six device items of §3.5. V5 (menu layer, selection kept under
the bar) and V6 (share-sheet caching after disabling) are measured there. Three-piece deploy from one commit: broker
jar, TakuAgent release APK, `AgentOSAssistant.apk` (the skill references ride in it).

## QA ① logic and concurrency — pending

## QA ② visual fidelity and restraint — pending

## QA ③ Pixel 9 end to end — pending
