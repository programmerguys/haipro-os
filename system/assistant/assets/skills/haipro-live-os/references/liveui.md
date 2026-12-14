# liveui/* — change any screen from its source, on the phone, with a personal version history

The phone keeps its own copy of the TypeScript source of its whole UI (TakuAgent's `src/`) and every version the
owner ever had. Edit a file and apply: the broker compiles it on the phone (esbuild, ~20–50 ms), links it against the
running base, signs the build with the phone's own key and hot-cuts the app in place (about a third of a second). No
computer is involved. If the new code does not reach its first frame within 3 s the app goes back to the previous
build by itself. If it runs but looks wrong, `liveui/undo`.

Each action is a `content call` on `content://org.agentos.assistant.open-access`, with the action as the method and its
flat JSON body as `--arg`. See "How to call" in [../SKILL.md](../SKILL.md) for the answer shape.

## What you can change

Everything under `src/` that is `.ts`, `.tsx`, `.js`, `.jsx` or `.json`:

| Folder | What it is |
| --- | --- |
| `src/livehome/` | the home screen (desktop): `LiveHomeRoot.tsx`, `liveHomeTheme.ts`, icons, wallpaper |
| `src/livehome/subpages/` | **live subpages**: whole boards beside the owner's icon page, one swipe away (`registry.ts`, empty as shipped). The place for any lasting board (see below) |
| `src/liveshell/` | the live shell and its primitives: the control center (`LiveControlCenterRoot.tsx`), **`designTokens.ts`** (the design guardrail), **`liveDataStore.ts` / `useLiveData.ts`** (the live data bus) |
| `src/liveapps/` | lock-screen canvas (`LiveLockCanvasRoot.tsx`) and the four system tools: clock, calculator, files, settings |
| `src/minusone/`, `src/components/` | the -1 page (`MinusOneChatRoot.tsx`: the Taku Bot chat, nothing else) and every shared component (`AgentChatScreen.tsx`) |
| `src/screens/`, `src/chat/`, `src/markdown/`, `src/settings/`, … | every other screen and view |
| `src/ui/`, `src/theme/`, `src/i18n/`, `src/hooks/`, `src/model/`, `src/state/` | the chat card kit, colours, fonts, copy, behaviour shared by all of them |

There is no `src/feed/`, `src/panels/` or `src/fusion/` page any more: the prefab Feed cards, the Panel pages and
the tabbed -1 page were removed. Anything those showed is now a live surface you write here, fed by the live data
bus ([livedata.md](livedata.md)); the feed's cards themselves (Taku Memory reminders, dining reservations) arrive on
the bus as the `feed.cards` topic.

`liveui/list` with a `prefix` shows what is there. Not editable: tests (`*.test.*`, `__tests__/`), screenshot harnesses
(`shots/`), native code (`android/`, `ios/`, `modules/`), packages (`node_modules/`), and anything outside `src/`
(native Kotlin needs a full build on the Mac).

## The Living OS primitives (use them in every surface you write)

```tsx
import {useLiveData} from '../liveshell/useLiveData';
import {themeFor, type, space, radius, safeArea} from '../liveshell/designTokens';
import {home} from '../livehome/HomeBridge';

const theme = themeFor('black');                       // background, text colours, statusBar: 'light'
useEffect(() => { void home.setStatusBarStyle(theme.statusBar); }, []);   // desktop only: keep the clock visible
const flight = useLiveData('trip.flight', {code: '', gate: '—', boardsAt: 0});   // re-renders only on this topic
```

- **Design tokens** (`designTokens.ts`): three surfaces (`black`, `warm`, `glass`), `text.onDark` / `text.onLight`,
  the type ladder (`caption` … `display`), the 8 pt grid (`space(n)`, `spacing`), `radius`, `touch` (48) and
  `safeArea` (16 side, 48 top, 150 bottom on the desktop). Stay inside them unless the owner asks for something else.
- **Data** never goes into the code: a value that will change is a bus topic, so the next update is a `livedata/set`
  instead of another `liveui/apply`.
- **The island** around the camera cutout is SystemUI's native Dynamic Island (`system/island`, `taku.island.v2`
  ongoing notifications), not code under `src/`. Never draw a second island in a live surface.

## Live subpages (动态活体副屏): boards beside the desktop, the icons untouched

The owner's desktop is their stock icon pages; keep them as they are. **A lasting board (a flight, a focus session, a
morning brief, a trip) is a new subpage**, not a rewrite of `LiveHomeRoot.tsx`. Rewrite the desktop itself only when
the owner asks for the desktop to change.

1. Write a new file in `src/livehome/subpages/` (default export, props `LiveSubpageProps` from `./subpageModel`:
   `width`, `height`, `topInset`, `bottomInset`, `language`, `active`), reading the bus with `useLiveData`:

   ```tsx
   import React from 'react';
   import {Text, View} from 'react-native';
   import {useLiveData} from '../../liveshell/useLiveData';
   import {themeFor, type, space} from '../../liveshell/designTokens';
   import type {LiveSubpageProps} from './subpageModel';

   export default function FlightBoard({topInset, bottomInset}: LiveSubpageProps) {
     const flight = useLiveData('trip.flight', {code: '—', gate: '—', boardsAt: 0});
     const theme = themeFor('black');
     return <View style={{flex: 1, paddingTop: topInset, paddingBottom: bottomInset, paddingHorizontal: space(2), backgroundColor: theme.background}}>
       <Text style={[type.display, {color: theme.text}]}>{flight.code}</Text>
       <Text style={[type.title, {color: theme.text}]}>登机口 {flight.gate}</Text>
     </View>;
   }
   ```

2. Register it in `src/livehome/subpages/registry.ts`:

   ```ts
   import type {LiveSubpage} from './subpageModel';
   import FlightBoard from './FlightBoard';

   export const liveSubpages: readonly LiveSubpage[] = [
     {id: 'flight', title: '航班', placement: 'after', component: FlightBoard},
   ];
   ```

   `placement: 'after'` puts the board right of the icons (swipe left to reach it), `'before'` left of them. `id` is a
   short lowercase slug (`[a-z][a-z0-9-]{0,39}`), at most 4 boards per side; a bad entry is skipped, never fatal.
3. `liveui/apply` (both files go live in one build) and `liveui/tag`.

Each board runs inside its own error boundary: if it throws, only that page becomes a small "出错了" card; the icon page
keeps working. To remove a board: delete its entry from `registry.ts` **and** its file (`liveui/write` with
`delete: true`), then apply. Deleting the file while the registry still imports it is refused
(`HOTPATCH_DEP_UNKNOWN`), nothing changes. `liveui/undo`, `liveui/checkout` and `liveui/revert` add and remove the
new file together with the registry, so going back is always one step.

## Streaming Live UI (流式区块): a screen that grows while you are still writing

When the owner should **watch a screen being built** ("边写边长出来", a brief, a trip board, a dashboard), do not write
files with `liveui/write`: put the UI **in your reply** as live-UI blocks. The phone's broker reads your reply as it
streams; the moment a block's end marker arrives, that block is written, compiled on the phone (~15 ms of esbuild) and
hot-cut onto the **streaming board**, the first page right of the owner's icons, while you write the next block. The
first block shows in seconds; every later one springs in below it, and the blocks already there glide to make room
without a flash. The chat shows one short line per block (`▦ 界面块「hero」`), never the source.

```text
先把航班卡放上来。
<<<LIVEUI_BLOCK id="flight" target="home" action="upsert">>>
import React from 'react';
import {Pressable, Text, View} from 'react-native';
import {openApp, tokens, useLiveData, type StreamBlockProps} from '../kit';

export default function Flight({width}: StreamBlockProps) {
  const flight = useLiveData('trip.flight', {code: 'NH968', gate: '—'});
  const theme = tokens.themeFor('black');
  return <Pressable onPress={() => openApp('jp.co.ana.android.tabidachi')}
    style={{width, borderRadius: tokens.radius.card, padding: tokens.space(2), backgroundColor: theme.background}}>
    <Text style={[tokens.type.title, {color: theme.text.primary}]}>{flight.code} · 登机口 {flight.gate}</Text>
  </Pressable>;
}
<<<END_LIVEUI_BLOCK>>>
接着是天气和行程。
<<<LIVEUI_BLOCK id="weather">>>
…
<<<END_LIVEUI_BLOCK>>>
```

Rules:

- **Order = importance.** Stream the block that matters most first (the core visual or the main action), then add the
  rest one block at a time. Blocks appear in the order you first stream them.
- **One block = one whole TSX module** with an `export default` component. It receives `StreamBlockProps`
  (`width` of the card, `language`, `active`). Import only from `react`, `react-native`, packages the app bundles,
  and `../kit`, which gives you `useLiveData` / `liveData` (the live data bus), `openApp(packageName)` (launch a real
  installed app), `home` (the desktop bridge), `tokens` (`src/liveshell/designTokens`), and `tone` / `homeType` /
  `motion` (the desktop's own look). `fetch` works: blocks are not sandboxed. Do not add your own entrance animation:
  the board springs every new block in (opacity 0→1, 14 dp up) and glides the others.
- **Markers**, each on its own line: `<<<LIVEUI_BLOCK id="…" target="home" action="upsert">>>` … `<<<END_LIVEUI_BLOCK>>>`.
  `id` is `[a-z][a-z0-9-]{0,39}`; `target` is `home` (the default, and for now the only board); `action` is
  `upsert` (default). The **same id again replaces that block in place** (its slot is kept), so you can stream a quick
  version first and a fuller one later.
- `<<<LIVEUI_BLOCK id="weather" action="remove">>>` takes one block off; `<<<LIVEUI_BLOCK action="reset">>>` clears the
  board (both have no body and no end marker).
- No Markdown fence is needed inside a block (one round the whole body is accepted and removed). Never put a marker
  inside a block's source.
- At most 32 blocks per reply and on the board; a block's source at most ~96 K characters.
- **A bad block costs only itself.** One that does not compile, has no default export, a bad id or no end marker is
  skipped and logged; blocks before and after it go live, and what was already on screen stays. If the owner reports a
  missing block, check `liveui/status` → `stream.blocks` and send the block again (same id) fixed.
- **One version per reply.** The blocks hot-cut one by one but are recorded once, when your reply ends, as one version
  of the personal branch (`streamed UI: flight, weather, …`). So `liveui/undo` takes the **whole streamed round** back
  in one step, and `liveui/tag` names it like any other version.
- The files live in `src/livehome/streamBlocks/blocks/<id>.tsx`, listed in `src/livehome/streamBlocks/registry.ts` (the
  broker writes both; keep the `// @stream-order:` line if you ever edit the registry by hand). You can still read,
  `liveui/write` and `liveui/apply` them like any file; the streamed protocol is just the fast way to build them.

Use whole-file editing (`liveui/write` + `liveui/apply`) for everything else: a subpage, the desktop itself, the lock
canvas, the control center, or fixing one line of an existing file.

## Copy-paste: one full round

```sh
D=content://org.agentos.assistant.open-access
hp() { if [ "$#" -ge 2 ]; then content call --uri "$D" --method "$1" --arg "$2"; else content call --uri "$D" --method "$1"; fi; }

hp liveui/status                                              # result.ready must be true
hp liveui/list '{"prefix":"src/livehome"}'                    # result.files: [{path, size, state}]
hp liveui/read '{"path":"src/livehome/liveHomeTheme.ts"}'     # result.content, result.sha256

# Write: put the whole new file in a JSON body (content as a JSON string, \n for newlines, \" for quotes),
# with expectSha256 from the read. Write the body with your file tool, then pass the file:
#   req.json = {"path":"src/livehome/liveHomeTheme.ts","content":"…whole new file…","expectSha256":"<sha256 from read>"}
hp liveui/write "$(cat req.json)"                             # result.sha256, result.state = modified

hp liveui/apply '{"dryRun":true}'                             # compile + check imports only
hp liveui/apply '{"summary":"桌面换成暖橙玻璃底板"}'             # result.outcome = committed, result.revId = "r7" → live now

hp liveui/undo                                                # 改歪了: back to the version before (r6), live at once
hp liveui/history                                             # every version: revId, summary, tags, isCurrent
hp liveui/checkout '{"revId":"r7"}'                           # forward again (redo), or any older version
hp liveui/tag '{"name":"暖橙玻璃"}'                             # bookmark the current version
hp liveui/checkout '{"tag":"极简黑金"}'                         # "切回昨晚那套极简黑金风"
hp liveui/export                                              # the whole personal branch as one JSON manifest
hp liveui/revert                                              # back to the factory UI (recorded: undo brings it back)
```

An answer over 256 KB comes as `resultUri`; read it with `content read --uri <resultUri>`.

## Always write a summary

Every `liveui/apply` that goes live is kept as a version with its `summary`. That summary is all the owner (and you,
next week) will see in `liveui/history` when they say "切回上周那个蓝色的时钟". Write what the owner would call it,
in their language, naming the screen and the look: `"锁屏时钟换成极简黑金，秒针去掉"`, `"聊天页气泡改圆角 18、发送键变橙"`.
Not `"edit"`, not a file name. Without one the broker writes `edit <file names>`.

When the owner likes a version, offer to `liveui/tag` it with a name they choose. Tagged versions are kept forever;
untagged ones are dropped after the newest 30.

## The loop

1. `liveui/status` → `ready` must be true. If not, `problems` says what is missing (tell the owner; the setup is
   `haipro live liveui deploy --serial <phone>` on the Mac, once per base build).
2. Find the file: `liveui/list` (`prefix: "src/components"`) → `files: [{path, size, state}]`.
3. Read it: `liveui/read` with `path` → `{content, sha256, state}`.
4. Write the whole new file back: `liveui/write` with `path`, `content` (and `expectSha256` from the read, so a
   concurrent change is not overwritten). Several files may be written before one apply. A new file anywhere under
   `src/` is fine (import it from an existing one).
5. `liveui/apply` with a `summary` → read `outcome`:
   - `committed`: live now, kept as version `revId`. `firstFrameMs` is delivery → first frame; `compileMs`,
     `commitMs`, `totalMs` too.
   - `compile_failed`: nothing was shipped. `errors: [{code, file, line, column, message}]`; fix and apply again.
   - `rolled_back`: the app could not start the build and went back by itself (`rolledBack: true`). The workspace
     still holds your edit: fix it, or `liveui/undo`. Applying the same broken bytes again is refused
     (`HOTPATCH_QUARANTINED`).
   - `pending`: the app was not running or the screen is off; it takes the build on its next start (kept as a version).
   - `rejected`: the app refused to stage it (`code`); nothing changed.
   - `noop`: nothing differs from what is already live.
6. To go back: `liveui/undo` (one version back; `steps` for more), `liveui/checkout` (any version or tag, newer ones
   too), `liveui/revert` (factory UI, or `paths` for some files). All of them apply by themselves.

## Versions (the owner's personal branch)

- A version (`r1`, `r2`, …) is the whole state of the UI: every file that differs from the factory UI. `head` is the
  version that is live; `"factory"` means the original UI.
- `liveui/undo` goes to the version the current one was made on. At the first version it goes to the factory UI;
  at the factory UI it answers `LIVE_UI_HISTORY_AT_FACTORY`.
- `liveui/checkout` jumps to any version by `revId` or `tag` (also forward again, after an undo), or to `"factory"`.
- Edits you wrote but never applied are not lost when you undo or check out: they are kept as a `draft` version
  (`draft` in the answer) that you can check out later.
- If a version does not go live (the app refuses it, or it crashes and rolls back), undo/checkout put the workspace
  back as it was (`restored: true`) and the head stays.
- A new base build (system update) starts at its factory UI. Versions made on the old base are still listed
  (`sameBase: false`); `liveui/checkout` with `rebase: true` writes their files over the new base (changes the
  update made to those same files are lost; check the screen afterwards).
- `liveui/export` returns `{schema: "haipro.liveui-fork/1", baseBuildId, revId, summary, tags, lineage, files: [{path,
  state: modified|new, sha256, baselineSha256, size, content}]}`: the owner's whole look as one file, for a new phone
  or to share. `content: false` leaves the file contents out.

## What the source may do

- Any TypeScript / TSX that esbuild understands (types are stripped, not checked: keep them right anyway).
- Import another file next to it (`./x`, `../livehome/y`), any first-party module the app already has
  (`../i18n`, `../native/hotBundle`, `../theme`), or a package the app already bundles (`react`, `react-native`,
  `react-native-svg`, `expo-haptics`, `expo-router`, …), also with `await import('…')`. A package the app does not
  bundle is `LIVE_UI_IMPORT_UNRESOLVED`: that needs a full build on the Mac.
- Loops with closures are fine (`for (const item of items) rows.push(() => pick(item))`): the compiler gives each
  iteration its own scope for the phone's Hermes. It refuses only a loop it cannot rewrite safely
  (`LIVE_UI_HERMES_LOOP_CAPTURE`): a `break`/`continue` to a label outside the loop, `yield` inside the loop, or a
  `var` declared inside it. Write that loop as `items.forEach((item) => …)` / `.map(…)` instead.

## Actions

| Action | Input | Output |
| --- | --- | --- |
| `liveui/status` | — | `{ready, problems, kit:{baseBuildId, files, esbuild}, workspace:{modified, new, clean}, hotpatch:{…}, history:{head, revisions, tags}, roots}` |
| `liveui/list` | `prefix?`, `changed?` | `{files:[{path, size, state: same\|modified\|new}], baseBuildId}` |
| `liveui/read` | `path`, `baseline?` (the original) | `{path, content, sha256, size, state}` |
| `liveui/write` | `path`, `content` \| `delete: true` (new files only), `expectSha256?` | `{path, sha256, size, state}` |
| `liveui/apply` | `summary` (what changed, for the history), `waitMs?` (5000), `dryRun?`, `force?` (recompile all changed files) | `{outcome, revId, parentRevId, recorded, modules, removed, changed, compileMs, buildId, rollbackIndex, firstFrameMs?, rolledBack, errors?, code?, hint?}` |
| `liveui/history` | `limit?` (50) | `{head, factory:{baseBuildId, isCurrent}, revisions:[{revId, parentRevId, createdAtMs, kind: apply\|revert\|draft, summary, tags, isCurrent, changedFiles, files, buildId, sameBase}], tags:{name: revId}, workspace:{matchesHead, unapplied}}` (newest first) |
| `liveui/undo` | `steps?` (1), `waitMs?` | as apply, plus `from`, `to`, `head`, `draft`, `restored?` |
| `liveui/checkout` | `revId` (`"r12"` or `"factory"`) or `tag`, `rebase?`, `waitMs?` | as undo, plus `summary`, `tags` |
| `liveui/tag` | `name`, `revId?` (default: the current version), `delete?` | `{tag, revId, summary, movedFrom, tags}` |
| `liveui/export` | `revId?` / `tag?` (default: the current version), `content?` (true) | the fork manifest above |
| `liveui/revert` | `paths?` (default: every file → factory UI), `waitMs?` | as apply, plus `reverted` (recorded as a `revert` version) |
| `liveui/stream/apply` | `blocks: [{id, target?, action?: upsert\|remove\|reset, content?}]`, `waitMs?` — what the broker sends for each block of a streamed reply (you stream markers instead; see above) | `{outcome, results:[{id, action, status: applied\|removed\|reset\|failed, code?, errors?}], batch, compileMs, totalMs}` |
| `liveui/stream/commit` | `summary?` — records the streamed round as one version (the broker does this when the reply ends) | as apply |
| `liveui/kit/install` | `path` (a liveui-kit.zip on the phone; the Mac's deploy does this) | `{baseBuildId, files, workspaceReset, archived, filled}` |

## Error codes

| Code | Meaning |
| --- | --- |
| `LIVE_UI_NO_KIT` | not set up on this phone yet: `haipro live liveui deploy --serial …` on the Mac |
| `LIVE_UI_KIT_INVALID` | the kit is damaged, or older than this broker (made for three folders, not all of `src/`): deploy again |
| `LIVE_UI_KIT_BASE_MISMATCH` | the app runs another base than the kits were made for: deploy again |
| `HOTPATCH_NOT_ENABLED`, `HOTPATCH_NO_KIT` | the hot patcher underneath is not set up: deploy again |
| `LIVE_UI_PATH_INVALID`, `LIVE_UI_PATH_OUTSIDE` | the path is not a plain source file under `src/` |
| `LIVE_UI_PATH_EXCLUDED` | a test, screenshot harness, native or package folder: not app source |
| `LIVE_UI_SYMLINK` | a symbolic link was found in the workspace or the history; nothing was read or written through it |
| `LIVE_UI_BASELINE_FILE` | a base file cannot be deleted; revert it instead |
| `LIVE_UI_WRITE_CONFLICT` | the file changed since your read; read again |
| `LIVE_UI_FILE_TOO_LARGE`, `LIVE_UI_NOT_TEXT` | over 512 KB / not UTF-8 |
| `LIVE_UI_HERMES_LOOP_CAPTURE` | a loop the compiler cannot give a scope per iteration (see above); use `.forEach`/`.map` |
| `LIVE_UI_HISTORY_AT_FACTORY` | undo at the factory UI: nothing older |
| `LIVE_UI_HISTORY_EMPTY` | tag with nothing applied yet |
| `LIVE_UI_HISTORY_UNKNOWN` | no such version or tag (`liveui/history` lists them; untagged versions beyond the newest 30 are gone) |
| `LIVE_UI_HISTORY_OTHER_BASE` | that version was made on another base build: pass `rebase: true` to use it anyway |
| `LIVE_UI_HISTORY_DAMAGED` | a stored version failed its checksum; it is not used |
| `LIVE_UI_TAG_INVALID` | empty, too long (64), looks like a version id (`r3`, `factory`), or has invisible characters |
| `HOTPATCH_QUARANTINED` | these exact bytes crashed the app before; change them |
| `HOTPATCH_DEP_UNKNOWN` | a module still imports a new file you reverted or deleted; revert the importer too |
| `LIVE_UI_STREAM_HEADER` | a block marker with a bad `id`, `action` or `target`: that block was skipped |
| `LIVE_UI_STREAM_UNTERMINATED` | no `<<<END_LIVEUI_BLOCK>>>` before the next block or the end of the reply |
| `LIVE_UI_STREAM_EMPTY`, `LIVE_UI_STREAM_NO_DEFAULT` | the block has no source / no `export default` component |
| `LIVE_UI_STREAM_TOO_LARGE`, `LIVE_UI_STREAM_LIMIT` | a block over ~96 K characters / more than 32 blocks in a reply or on the board |
| `LIVE_UI_STREAM_ID`, `LIVE_UI_STREAM_TARGET` | `id` not `[a-z][a-z0-9-]{0,39}` / a target other than `home` |
| `LIVE_UI_STREAM_REGISTRY` | `streamBlocks/registry.ts` lost its `// @stream-order:` line (edited by hand): `liveui/revert` it |
| `LIVE_UI_COMPILE_FAILED` | (stream results) that block did not compile; the others went live |
| `HOTPATCH_INBOX_BUSY`, `LIVE_UI_BUSY` | another push is waiting in the app's inbox / being shipped; retry in a few seconds |

`liveui/apply` answers `recorded: false` with `historyError` when the build went live but the version could not be
kept; tell the owner, the UI itself is fine.

Every apply goes through the hot patcher, so `evolve/undo`, `evolve/clean` and the Quick Settings tile **撤销改动**
undo it as well (the ledger records it as `external`); after such an undo, `liveui/status` shows the workspace still
holding your edit and `liveui/history` still names the version as current until you undo or check out with
`liveui/*`. Prefer `liveui/undo` for changes made here. A module another lane put in the overlay (`hotpatch/apply`) is
left alone by apply, undo and checkout; `liveui/revert` with no paths (the factory UI) clears it too.
