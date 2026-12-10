# FM-5 · The −1 page as the notch panel: run strip and four tabs

Branch `feat/fusion-fm5-minusone-tabs`, from `origin/main` @ `482b344a` (every other Wave 1 part is merged: FM-0,
FM-C1, FM-1, FM-2, FM-3, FM-4, FM-6A, FM-6B). Author: Claude Fable 5.2 (design sub-agent). Not merged by its author
(gate G2): it waits for the three independent QA passes below. Contract §3.6, visual §2.2–§2.5, red lines §2.8;
reference frames `d1`–`d4` and `e4` ([`../board/frames/`](../board/frames/INDEX.md)).

## What landed

JS (`system/agent-app/src/fusion/`, all of it ships with a hot push of the overlay; no APK change):

- `page/index.ts` registers `FusionPage` with FM-0's `registerFusionPage`; `MinusOneFeedRoot` then renders it around
  the chat.
- `page/FusionPage.tsx`: the page. Header (run strip + tabs) at the top; every body, the chat included, takes the
  rectangle under it. The chat is the element `MinusOneFeedRoot` built, always mounted, under a chat host with
  `chrome: 'bare'` (`page/ChatTab.tsx`), so its draft, reading position and controller survive every tab change. The
  other three tabs are mounted only while they show. A fault in the page's own drawing falls back to the
  conversation alone, as the −1 page was before Fusion.
- `page/FusionRunStrip.tsx` over `runStrip.ts`: rows from the snapshot (needs you → running → one result of the last
  hour), two rows collapsed, five expanded, 「还有 N 件」 beyond that; the in-place answer with its waiting state and
  its three ways back (failed, not confirmed in time, answered elsewhere).
- `page/FusionTabs.tsx`; `page/AppsTab.tsx` (the Assistant's Panel directory, `src/panels`); `page/SavedTab.tsx`
  over `saved.ts` (FM-4's `fusion/saved/list` and `get`: paging, 300 ms search, answers that belong to their search);
  `page/SettingsTab.tsx` over `rules.ts` (`fusion/rules/get` and `set`: one change at a time, shown at once, put back
  with one line when refused); `page/LcdNumber.tsx` (the dot-matrix counts).
- `pageState.ts`: tab and strip in the `fusion.page` state cell (restored after a hot cut, a rollback or a
  `kill -9`), and the watcher for Home's arrivals.
- `page/pageLayout.ts`, `page/pageTheme.tsx`, `page/pageIcons.ts`, `page/pageBinding.ts`; `src/i18n/fusion.ts`
  (Chinese and English).
- `page/shots/`: the page on the web with the board's content, for the visual audit (not reachable in the app).
- Tests, flat in `src/fusion/`: `runStrip.test.mjs`, `pageState.test.mjs`, `rules.test.mjs`, `saved.test.mjs`,
  `fusionPageLayout.test.mjs` (63 tests).

Broker (`system/assistant/broker/org/agentos/lab/`, group `rules` + `apps`, loaded by name by `FusionActions`):

- `FusionPageActions`: `fusion/rules/get`, `set`, `recent`; `fusion/apps/list`. No feed section: the page pulls.
- `FusionRulesView`: the perception hub's configuration as "who may interrupt me"; three presets, each exactly a
  pair of hub settings; a rule's switch; today's counts kept in `<runtime>/haipro/fusion-rules.json` (two numbers, a
  day and a watermark; no event content), counted once a minute so they survive the hub's 200-event memory and a
  broker restart, and started again at local midnight; the notch's hourly limit and its two day counts as FM-1's
  ledger reports them in the feed's `budget` section.

Tools and docs: `flavors/haipro/fusion/cli/rules.py` (`haipro fusion rules get | set | recent | apps`),
`flavors/haipro/fusion/demo/fm5-page.sh` (the device round), `flavors/haipro/fusion/demo/fm5-shots.sh` (the
off-device visual audit), skill reference `haipro-fusion/references/page.md`.

Host tests: `system/assistant/test-fusion-rules-host.sh` (+ `tests/fusion-rules/`),
`flavors/haipro/tests/test_fusion_rules_cli.py`.

## Shared-file touch (one, test only)

`system/agent-app/src/fusion/fusionPage.test.mjs` (FM-0's test) asserted "no page is registered in FM-0" by importing
`page/index.ts`. FM-5 is the PR that registers one, and that entry now imports React Native components, which a node
test cannot load. The first test now checks the same two facts without loading it: the registry starts empty, and the
entry calls `registerFusionPage(FusionPage)`. The other three tests in the file are unchanged. No FM-0 seam file,
no `AgentChatScreen.tsx`, no `chatHost.ts`, no `tokens.json`, no `redline_scan.py` allow-list entry was touched, and
no file of FM-1, FM-2, FM-3, FM-4, FM-6A, FM-6B or FM-C1.

## How the page meets the parts that merged before it

Read against their merged code, not against the contract's wording. Three of the five rows end in a gap that this
PR cannot close from its own files; each is spelled out under "Seams owed".

| Part | What the page uses | Works today | Gap |
| --- | --- | --- | --- |
| FM-1 tasks | snapshot `tasks`; `fusion/task/answer {taskId, askId, optionId}`; `fusion/task/open {taskId}` | strip rows, the in-place answer, an answer refused or already given elsewhere | `task/open` records and returns the thread, it opens nothing: 「查看」 opens the app on its main chat, not on the task's own conversation (seam 3) |
| FM-1 ledger | the snapshot's `budget` section, read in the broker (`FusionRulesView.attach`) | Settings shows the hourly limit the notch really uses and adds the notch's two day counts to 放行 / 静默 | the ledger keeps no user settings: 打断预算 and 长任务上刘海 are shown, not changeable (seam 2) |
| FM-4 saved | `fusion/saved/list`, `fusion/saved/get` | the list, search, paging, the whole text of a text or link item | nothing opens a file, an image or a Notebook entry (seam 5) |
| FM-6B widget | `FusionHost.minusOneArrivals` through a Live-OS call | Home scrolls to the −1 page | no native call hands the arrival to JS, so the tab and strip the widget asked for are not applied (seam 1) |
| FM-0 | `registerFusionPage`, `chrome: 'bare'`, the feed, `fusion.page` cell, `fusion.appearance`, tokens | all as specified | see seam 4 |

## Choices the contract left open, and where I departed from its wording

**Layout and layering**

- **The chat is confined to the rectangle under the header.** The contract has the chat fill the page with a top
  inset. The chat screen sizes and dims its own sheets (a Task's run sheet is 85 % of its host) against the rectangle
  it is given; filling the page would put the strip and tabs on top of an open sheet's title and close button, and a
  tap there would switch tabs instead of closing it. Confined, the chat's sheets stay under the header and can always
  be closed; the visible result is the same (messages disappear 18 dp under the tabs). Cost: the chat places a
  long-press menu's lifted card by window coordinates, so on the −1 page it lands lower than the message by the
  header's height while the menu is open (seam 4).
- **Under the chat the page paints a compensating colour.** The −1 chat lays a translucent tint over whatever is
  behind it. With the page colour itself behind it, the Chat tab would be darker than the other three; the page
  solves `under·(1−a) + tint·a = page` so all four tabs show `page` (`pageLayout.underChatColor`, tested for both
  appearances).
- **Switching a tab or expanding the strip is instant**, as on the board. What moves: the tab pill and its label
  (200 ms, `ease`), a switch (200 ms), a press (0.97 in 120 ms). With reduced motion nothing travels and colours fade
  in 120 ms. The page's motion does not wait for `AppState`: on the −1 page the app's Activity is not in front.

**Run strip**

- **Order.** The contract says running tasks go "by latest update". Rows would then swap places with every progress
  step. The strip orders needs-you by longest waiting and running by latest start, so a row never moves because
  another task progressed, and a new ask lands under the asks already there (the button under a finger stays put).
  One consequence: an old task that goes back to running after its ask is answered takes its place by its start,
  which with more than five tasks can be under 「还有 N 件」.
- **A failure is a result.** The most recent finished task of the last hour shows whether it is done or 没做完 (grey
  dot); stopped tasks never show.
- **One tap answers only when that is unambiguous**: the source allows it, at most two options, exactly one marked
  primary. Otherwise the button is 「查看」. A two-option ask with no primary does not guess.
- **「查看」** tells the broker the task was looked at (`fusion/task/open`: an ended task then never lights the notch
  again) and opens the app's conversation, whether or not that call got through.
- **「还有 N 件」 opens the existing All Tasks sheet component** (`src/chat/AllTasksSheet`) fed with the snapshot's
  tasks. The chat's own sheet cannot be opened from outside the chat screen.
- **A tap on the card toggles it** (the board's behaviour); only a row's button acts. A finished row has no tap
  target of its own. Open question for the design review: should a tap on a finished row open its conversation?

**Tabs**

- **Apps** are the Assistant's Panel directory. A Panel has a title and nothing else, so a card shows the generic
  app icon, 「更新于 …」 and a colour by its place in the list (the board's order of six). 「说一句，做一个」 switches to
  Chat; it cannot focus the composer from outside the chat screen.
- **Saved** follows FM-4 as merged: `{items, hasMore, notebook}`; a row shows a text item's words (the store's 200
  character preview) and reads the whole text with `fusion/saved/get` when opened. Rows that FM-4 cannot open (a
  file, an image, a Notebook entry) open in place and say where the original is. The store does not record how an
  item came in, so the second line says 「文字 / 链接」, not the board's 「选中的文字 / 分享」. The search box says
  「搜索收藏」: the board's 「或在对话里用 @ 引用」 is not built.
- **Settings.** The three presets (the contract names none): `silent` = record everything, `context` = what matters
  rides along with the next turn (the hub's default), `wake` = what matters wakes Taku. A row's subtitle says what its
  rule really does (「命中就叫醒 Taku，一行告诉你」), not the board's 「原话上刘海，一行」; the preset's says 「不响，只记录」,
  not 「每天 20:00 汇总到聊天」 (there is no daily digest). The preset and the budget open their choices in place
  under the row (the board draws only the value). There is no wake word in this build: its row is drawn off and
  dimmed, and says so.
- **The notch's two rows have three states**, by what the phone really does (`rules.notchSettings`): changeable
  (a broker group keeps them as user settings: none does yet); fixed (the notch is on the phone: the row shows the
  limit the notch uses and says 「这一版还不能在这里改」, long tasks are drawn on and dimmed); absent (no notch: both
  dimmed, and say so). The view names whose number the limit is in `budget.source` (`settings`, `notch`, `default`).
- **Counts.** 放行 = events that woke Taku today, plus the notch's cards and hints that grew into text; 静默 =
  events recorded, injected silently or muted, plus asks the notch held back as a solid line. Not counted: delegated
  results, events from a source that is off, merged repeats. A snapshot published before local midnight carries
  yesterday's notch counts; they are not shown as today's.

**Visual**

- **Numerals are drawn, not set in Doto** (the app bundles no Doto, FM-0b): square dots on 5 × 7, the common
  character-display shapes, at the board's cell size, advance and baseline. Two digits differ from Doto's by a dot
  or two.
- **Latin tracks −1 %** (tokens, contract §2.3). The reference frames were rendered without tracking in screen text,
  so a line of Latin is up to 2 % shorter than in the frame.
- **Text in fixed-height chrome grows with the system font size up to 1.3×**; body text is not capped.
- Dark is the board's proposal; the page follows the chat's appearance unless `fusion.appearance.params.minusOne`
  says otherwise (read at mount, on an appearance change and at each tab change).

**Other**

- `fusion/apps/list` answers an empty list and points at `panels`.
- Two tools the contract did not list: the host CLI `haipro fusion rules`, and `demo/fm5-shots.sh`.

## Seams owed (none taken here)

Ordered by what a user would notice first. Each names the file class that would have to change.

1. **Arrivals reach Kotlin, not JS.** FM-6B's widget asks Home for the −1 page at a tab and with the strip open;
   FM-0 publishes that on `FusionHost.minusOneArrivals`; nothing hands it to the page. Needed in FM-0's
   `FusionInstaller.kt`, beside `fusion.feed.wait`: the Live-OS call
   `fusion.page.arrival.wait {after, timeoutMs ≤ 25000}` →
   `{ok, arrival: {sequence, tab, expandStrip, ageMs} | null, timedOut}`. The page already follows it
   (`pageState.watchArrivals`, tested against exactly this shape; on a runtime without the call it asks once and
   stops). Until then the widget lands on the page as the user last left it.
2. **The notch keeps no user settings.** The contract has 打断预算 and 长任务上刘海 written to "`FusionLedger`'s user
   settings, which win over the policy default". As merged, the ledger's `hourLimit` is whatever Home last reported
   from its policy (`fusion.notch.params`), and nothing switches long tasks. This PR therefore shows both and
   changes neither, and contract device item 4 (budget to 1, long tasks off) cannot pass. Two ways to close it, a
   decision for the contract's owner:
   - in FM-1's files: the ledger stores `hourLimit` and `longTasks` as user settings, Home's admission reads them
     from the snapshot's `budget`, and `FusionTaskActions` registers `ledger.settings.get` →
     `{hourLimit, longTasks, longTaskAfterMs?, dayGrown?, daySilenced?}` and `ledger.settings.set` ← `{hourLimit}`
     or `{longTasks}`. `FusionRulesView` already calls both by name and is host-tested against a stand-in;
   - or `fusion/rules/set` writes the policy table through `LivePolicyBus`. No new seam, but the Settings tab then
     competes with every other writer of that table, including the "push an all-`none` table" circuit breaker. I did
     not do this without being asked: it changes who owns a policy port.
3. **A conversation cannot be opened by thread from the −1 page.** `ChatHost` has `openConversation()` (the main
   chat) and `navigate(route)`; FM-1's own card starts the Activity with a `threadId` extra, which JS cannot do.
   Needed: `ChatHost.openThread(threadId)` (FM-0 class). The page would pass the `threadId` that `fusion/task/open`
   already returns.
4. `AgentChatScreen` (FM-0 class): measure a long-press target against its own host; an opener for its All Tasks
   sheet and a way to focus its composer from the page; and the root should withhold its first-frame report when a
   registered page failed to draw. Today `MinusOneFeedRoot` reports the first frame whatever its children did, so a
   bundle whose `FusionPage` throws is committed, not rolled back (device item 1's poison test will show this; the
   page then falls back to the conversation alone).
5. FM-4: an action that opens a saved file, image or Notebook entry with its owner (`fusion/saved/open {id}`), and
   optionally how an item came in (`via`).
6. Platform: the −1 surface gets no visibility event, so the feed's long poll cannot pause while Home shows another
   page. While nothing changes that is one parked native wait and no JS.

## Visual audit, off-device

`flavors/haipro/fusion/demo/fm5-shots.sh` renders the real page on the web with the board's content and compares it
with the ten reference frames. Author's run (Chrome 158, 412 × 917 dp at 2.625):

| What | Result |
| --- | --- |
| Rectangles of strip, rows, tabs, app cards, saved rows, count tiles, settings groups (52 per theme) vs the board's DOM | all ten shots match; largest difference 0.05 dp (tolerance 1 dp) |
| Flat colours at 33 points per theme (page, card, trough, dots, steps, dividers, five app colours, tray, rings, switch) vs the frames' pixels | largest difference 1 per channel |
| Ink boxes of text and icons at 39 regions per theme vs the frames' pixels | within 1 dp, except: Latin runs shorter by the −1 % tracking (≤ 2.3 dp on the strip, 6.1 dp on a two-line English text); tab labels 1.1 dp high and the search placeholder 1.5 dp high on the web (the browser rounds half-leading for a 36 px and a 15 px line box; the phone lays text out itself); and the lines whose copy differs (below) |
| Dividers | on the same pixel rows as the board's (`box-shadow: 0 -1px`) |

The first row is what the script checks and prints; the other three were measured once with throwaway scripts
against the frames' pixels and are not re-run by it.

Known differences from the frames, by design: the copy listed above; the numerals' shapes; no notch plate and no
status bar (the system draws those); the conversation itself (it is the app's chat, not the board's sketch).

To be measured on the phone (QA ③): where Chinese text sits in its line. Android takes a line's metrics from the
faces actually drawn; by its rule an all-Chinese line should sit 0–1.3 dp lower than on the board (largest for
15 sp / 1.45). If it does, the fix is a per-token nudge in `pageTheme.tsx`.

## The bound page, run off-device

The tests above drive pure modules and the presentational page. The part that binds them to the phone
(`BoundPage`: the feed, the state cell, the broker calls, the real chat under `chrome: 'bare'`) cannot be loaded by
a node test, and no phone was touched. It was run once in headless Chrome: the real `MinusOneFeedRoot` on the web,
over a stand-in for the `TakuAgent` native module that answers `liveOsCall`, `liveOsCallAsync` and `call` with
wire-shaped JSON (a seven-task snapshot, FM-4's list and get, this PR's rules view, the Panel directory). The
harness is not in this PR.

| Exercised | Seen |
| --- | --- |
| Snapshot → strip | two rows collapsed; five and 「还有 2 件」 expanded; no strip without a feed |
| In-place answer | `task/answer {taskId, askId, optionId}` sent once; the row waits, then follows the next snapshot; a refusal puts the button back with 「没送到，再点一次」 |
| 「还有 N 件」 | the All Tasks sheet lists all seven and closes |
| Apps | `panels describe` / `list`; a card sends `panels open` |
| Saved | first page of 30; the second asked for near the end of the list and no third; a search sent once after typing stops; a text row reads its whole text with `saved/get` |
| Settings | a switch sends `rules/set` with the revision it read, the preset with the next one; a stale revision puts the switch back with one line that leaves after 4 s; the fixed and the changeable notch rows; Light and Dark |
| Arrival, reload | an arrival opens the asked tab and expands the strip; after a reload the tab and the strip come back from the cell |
| Console | no error from this PR's code |

This found two faults that the tests had not, both fixed here: 「查看」 did nothing once FM-1's real `task/open`
succeeded, and Settings showed shipped defaults where the notch reports live values.

## Local DoD (author's run, 2026-12-10, on the tree above)

| Check | Result |
| --- | --- |
| `system/agent-app`: `npm test` | 1389 tests, 1388 pass, 0 fail, 1 skipped (the optional real split build, as on `main`); 63 of them are this PR's |
| `system/agent-app`: `npm run typecheck` | pass |
| `system/agent-app`: `npx eslint src` | clean |
| `npm run check:fusion` | tokens match, 19/19 fixtures, red lines: 107 files, 0 violations (the scan covers `src/fusion/**` and `Fusion*.java`, so all of this PR's code) |
| `python3 scripts/check_structure.py` | ok |
| `bash system/assistant/test-fusion-rules-host.sh` (JDK 17; android.jar pass with `-Xlint:all -Werror` on the two page sources + API check) | 165 checks passed |
| The other parts' broker host tests: `test-fusion-{core,saved,tasks,fleet,field,wheel,sidekey,island-payload}-host.sh`, `test-liveos-families-host.sh` | all pass (`tasks` needs `TAKU_KOTLINC` for its last stage) |
| `python3 -m unittest flavors/haipro/tests/test_fusion_*.py` (seven files) | 71 tests OK |
| `TAKU_KOTLINC=… bash system/assistant/build.sh` (Python 3.12, JDK 17) | built; `broker-classes.jar` holds `FusionPageActions` and `FusionRulesView`, the APK holds `skills/haipro-fusion/references/page.md`; android API check: 0 references missing |
| `flavors/haipro/fusion/demo/fm5-shots.sh` | all ten shots match the board, 0.05 dp |

`chrome: 'full'` is untouched: `AgentChatScreen.tsx`, `chatHost.ts` and `MinusOneFeedRoot.tsx` are byte-identical to
`main`, and the tests that pin the full chrome pass unchanged.

Outside the gates: the whole `flavors/haipro/tests` directory does not pass on a clean `origin/main` either
(`test_apply_flavor` × 4 and `test_hotpush_wifi` × 3 fail there; `test_liveos_shell_cli`'s
`test_missing_apk_and_no_cert_check` fails there when run alone and passed in a full run). The same eight are the
only ones that fail on this branch; none is in a file this PR adds or changes.

Not run here: the Pixel 9 round. Nothing was installed on or pushed to a device.

## Pixel 9 DoD (`flavors/haipro/fusion/demo/fm5-page.sh`) — open

`check`, `plan`, `push [N]`, `tabs`, `strip`, `settings`, `saved`, `survive`, `cleanup` cover the six device items of
§3.6. `strip` uses FM-1's probe tasks and removes only its own. The JS goes up as an overlay (`haipro ship --hot`);
the broker group needs the broker jar and, for the skill reference, `AgentOSAssistant.apk` from the same commit.

Known before the round: item 4 stops at "the two rows show what the notch uses" (seam 2); the widget's arrival is
not applied (seam 1); 「查看」 opens the app's main chat (seam 3); item 1's poisoned bundle is not rolled back
(seam 4). The script itself was checked for syntax only.

## QA ① logic and concurrency — pending

Where to look first: `saved.ts` (tickets across paging and search), `runStrip.ts` (answer marks against snapshots
arriving out of order), `rules.ts` (one change at a time; a refresh landing during a change), `FusionRulesView.tally`
(watermark, same-millisecond events, day change, clock set back) and `reported` (a snapshot from before midnight),
`pageState.watchArrivals` (stale first answer, empty waits).

## QA ② visual fidelity and restraint — pending

## QA ③ Pixel 9 end to end — pending
