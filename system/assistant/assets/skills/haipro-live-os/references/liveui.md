# liveui/* — change any screen from its source, on the phone, with a personal version history

The phone keeps its own copy of the TypeScript source of its whole UI (TakuAgent's `src/`) and every version the
owner ever had. Edit a file and apply: the broker compiles it on the phone (esbuild, ~20–50 ms), links it against the
running base, signs the build with the phone's own key and hot-cuts the app in place (about a third of a second). No
computer is involved. If the new code does not reach its first commit within the 1.5 s trial deadline the app goes back to the previous
build by itself. If it runs but looks wrong, `liveui/undo`.

Each action is a `content call` on `content://org.agentos.assistant.open-access`, with the action as the method and its
flat JSON body as `--arg`. See "How to call" in [../SKILL.md](../SKILL.md) for the answer shape.

## Designing an interface

Use the [design defaults](design.md) when creating or editing a visual surface. Keep the owner's
style choices. Read [visual review](design-review.md) to check layout, interactions and real state.
These references also apply when editing via the shell. Never use a Feed layout as a universal form.

## Turn-bound proposals

When offered, `taku_phone.live_ui` is an alternative native tool for a live, authorized phone
conversation. The runtime provides the caller and turn. Never supply their IDs. All calls
respect the session's write policy, including reads. Use the existing `liveui/bootstrap`
on a provisioned host if the installed base still needs initialization.

The first successful `status`, `search` or `slice` of a native turn supplies `designDefaults` once.
A checked `preview` includes `designReview` and supplies the defaults too if inspection was skipped.
These are advisory visual references from the Assistant APK, separate from `checks`. If absent
on an older or mismatched installation, consult the linked files. They are not arguments, tests or
authorization. No change to `content call` schemas.

- `{"action":"status"}` returns readiness, current history and which extra checks are configured.
- `{"action":"search","query":"literal"}` finds a case-sensitive string. Inspect a window with
  `{"action":"slice","path":"src/Screen.tsx","start":1,"count":30}`. Use the SHA of the full file.
- `preview` takes `files` with one to eight distinct paths. An existing file needs `path`,
  `expectSha256` and an `edits` array of unique disjoint literal `before` and `after` pairs.
  A new module needs `path`, `expectSha256` set to `absent` and the full text in `content`.
  Connect it to an installed entry in the same proposal. A new preview replaces the old one,
  even if the new one fails. No files are staged in the owner's workspace by a preview.
- Optional `test` on a file requires the isolated development checks, one literal edit, and a
  complete replacement block including braces as `after` for a synchronous parameterless
  TS/TSX arrow. Give `setup` (plain JS setting synthetic inputs on `globalThis`) and `check`
  (pure JS Boolean expression). The isolated VM installs available call recorders, for example
  `observed.emit[0]` is the first argument of the latest recorded `emit` call. Provide the
  receiver data in setup. Use no private data. Only the supplied blocks are tested.
- `checked` gives a private `proposalId`, a `planDigest`, scope and `checks`. `compile_only`
  means no semantic or interaction test. Read the file and test counts even on `verified`.
  `compile_failed` or `test_failed` gives no publishable proposal. When setup has passed but
  the body failed, the same turn must preserve the original literal anchor, setup, assertion
  and recorded call paths for another preview on that version of the file. Removing or changing
  the test returns `LIVE_UI_TEST_CHANGED`. Fix the implementation or stop. An invalid setup
  can be corrected before any body has run.
- `publish` takes the returned `proposalId`, `expectedPlanDigest` copied from `planDigest`,
  and a brief `summary` (1–240 characters). Publication consumes the proposal, even on failure.
  Recheck the effective revision and actual behavior. Never repeat an uncertain delivery.
  `discard` takes only the `proposalId` and drops the proposal without changing the workspace.
  Both actions also need the `action` field.
- Handles are in memory only and expire after 10 minutes or at turn end. A new preview,
  loss of authorization or broker restart invalidates them. On `LIVE_UI_PROPOSAL_EXPIRED` or
  `LIVE_UI_PLAN_STALE` inspect current state again. Preserve other edits on `LIVE_AUTHOR_DRAFT_EXISTS`
  and `LIVE_UI_WRITE_CONFLICT`. `LIVE_UI_TEST_UNAVAILABLE` means the requested isolated test
  cannot run. `LIVE_UI_CANCELLED` means authority ended. Do not claim success on any of these.

Use `history` to read current versions, the results of recent changes and pending work.
For an explicit request to undo the latest change, read `history` first. Require no pending
work, a clean workspace, and a current non-factory revision. Then call `undo` with
`expectedRev` from `effectiveRev` and `expectedBuildId` from `effectiveBuildId`. The
version row's historical build ID may differ. Confirm `committed` and check the actual
parent through a fresh `history` plus the original interface. The operation keeps history
and user data. Never retry an unconfirmed undo without re-reading the current state.

This tool does not change `content call` methods, their caller policy or their request formats.
The regular shell remains available for history and undo. Do not share proposal handles across sessions.

## Local inference on an isolated development emulator

Only an unlocked owner can use `liveui/*`. In an explicitly provisioned, offline emulator
`liveui/status` can also report `localAuthor`. This is a development override for a host without
an installed agy runtime. The configured engine may still say `agy`. Check the actual task runtime
`liveos-local`. Never send unrelated chat to this emulator. The override treats eligible text
turns as code requests. It is absent by default and unavailable on a physical phone.

Use the ordinary chat composer. Use a fresh, trusted owner text submission in full permission
mode, with no attachments, queued steering or screenshot. Do not forge tasks or transfer keys.
`enabled` indicates registration and `verified` indicates the last runner and model file check,
not a successful edit. `busy` and `last.phase` describe work in progress. For navigation the local runtime may
match visible controls in the foreground Agent UI to unique static identifiers in the installed
source. It passes only the matching identifiers and source locations to the model, never the
view hierarchy or editor contents. A source location alone cannot verify a behavior.
Look for a committed history entry and matching runtime as below. A match can be a control label or accessibility description.
It does not verify rendered pixels, a gesture, interaction or persistence. Test these separately.

A request has at most 16 model actions, 8 changed files and 12 edits.
For a named control in a previously changed source file the device can identify one complete
JSX line. Ambiguous, dynamic, stale or unmatched controls use ordinary discovery. The model
can decline or explore more broadly. A direct substitution affects the indicated fragment only.
It requires a fresh full-file hash check, a private preview, an explicit publish and revalidation.
A preview digest does not prove the requested behavior. After six consecutive
navigation calls with source in view and no edit, the model must propose a change or abstain.
A proposal still requires an explicit publish action by the model and a checked preview.
A compile failure keeps the proposal private. On a syntax error close to a known edit the model can
replace only its previous change or stop. If the edit split an opening tag, the existing element is
kept intact and the model may insert a sibling in front of it. The runtime recompiles a repaired
candidate privately against the checked source snapshot. This does not write the live workspace,
issue a signature or change versions. Only an explicit publish command can recheck that digest
and apply a repair. A stale digest or changed workspace invalidates the request. No publication takes place on
`LIVE_AUTHOR_INVALID_REPAIR`, `LIVE_AUTHOR_DUPLICATE_ANCHOR`, `LIVE_AUTHOR_UNCHANGED_REPAIR`
or `LIVE_AUTHOR_REPAIR_NOT_CONFIRMED`. A generated acceptance check is a prediction. Verify the
observable behavior separately. Timing samples in private task records include nested model and
compiler times. Do not add them to the overall turn time or infer display latency from them.

With `localAuthor.typeCheckEnabled=true`, a pinned local checker compares the current and proposed
TS/TSX source in memory before activation. New unknown names or members (TS2304, TS2339,
TS2551, TS2552), use before declaration (TS2448) and self-referential initializers (TS7022) block publication.
LiveOS diagnostic 90001 (`LIVE_UI_HOOK_IN_HANDLER`) also blocks direct calls to imported React
hooks inside JSX event handlers. Use bindings from the enclosing component. Indirect calls and
custom hooks can escape this check. Exercise the changed interaction before claiming success.
The first new member error can point to existing callback usage. These examples are read-only.
The checker can report field names observed on the same local binding. The author can use
these as hints while generating a raw block or abstaining. No source from an example is
automatically applied. The same compiler, scope, test and confirmation rules apply.
Private step records include the compiler location and diagnostic fingerprint, and the
size, line count and digest of the submitted repair. Failed attempts also consume time.
A scoped callback repair must match exactly one newly parsed arrow body or it is refused.
When `localAuthor.callbackTestConfigured` is true on an offline test AVD, an AST-scoped callback
repair must pass the isolated Hermes test before publication can be confirmed. The agent supplies
synthetic global bindings and a boolean check. The phone supplies the exact proposed body.
For verified calls whose returned values are unused, the compiler can suggest recorder
paths on the actual receivers. The isolated VM records the latest arguments on
`observed.<method>`. When recorders are present, another fresh process must first
evaluate the setup and establish a false initial assertion. `invalid_fixture` refuses
the test before the candidate is called. No fixture function reaches the real UI.
The assertion must change from false to true and stay false around an empty callback in a fresh
runtime. After an assertion failure or exception the model may revise the same body once.
The device rechecks the block and replays the identical fixture and assertion. It records
the same fixture digest for both executions and requires explicit publication after success.
A timeout, failed retry, missing proof or changed APK prevents confirmation.
`callbackProbeSha256` identifies the expected APK. This mode covers synchronous plain JavaScript
body repairs with no parameters only. With this mode active,
`LIVE_AUTHOR_PROBE_CONFIGURATION` means a missing type check or an invalid configured digest.
`LIVE_AUTHOR_PROBE_UNSUPPORTED` rejects async callbacks, parameter lists and ambient caller state.
`LIVE_AUTHOR_PROBE_UNAVAILABLE` or `LIVE_AUTHOR_PROBE_UNCONFIRMED` means the worker or its
receipt could not be verified. Ordinary edits and direct initial publications do not get this check.
A passing fixture gives no proof of real UI bindings, rendering or external effects.

On that AVD only, root/system/shell can run a separate synthetic diagnostic without modifying
any workspace. Supply a fresh 32-hex ID and use `content write --uri content://org.agentos.liveprobe/run/ID`
with at most 65536 UTF-8 bytes on stdin, then `content read --uri content://org.agentos.liveprobe/result/ID`
once from the same UID. Send JS returning a final strict boolean, or `LIVEOS-CALLBACK/1`,
a newline and a JSON object with string fields `setup`, `body` and `check`. Never include
user data. The result contains `sha256`, `isolatedUid`, `pid` and `status` (`passed`, `failed`,
`exception`, `timeout`, `invalid` or `unavailable`). Missing proof is a failure. The isolated
worker has a 1500 ms deadline. Unread results expire after 30 s.

The checker inspects one file at
a time with no project imports. It cannot establish runtime correctness or check every imported
type. `LIVE_AUTHOR_TYPE_UNAVAILABLE` and `LIVE_AUTHOR_TYPE_TIMEOUT` prevent this proposal from
being published. Check the file identity and the active build before retrying.

`LIVE_AUTHOR_UNREFERENCED_MODULE` means a new source module lacks a compiled dependency
path from a changed, installed module. Connect it to an existing entry and preview the entire
proposal again. A static dependency does not guarantee the runtime will use it.

On `LIVE_AUTHOR_BUSY`,
wait for the active turn. On `LIVE_AUTHOR_NOT_ADMITTED`, inspect the current permission and
ask for a new authorized request. After cancellation, timeout or an unconfirmed publication,
read history, status and runtime before retrying. A committed version can outlive a cancelled
request. Never overwrite unrelated drafts or automatically undo another edit. On
`LIVE_AUTHOR_FILE_UNSAFE` or `LIVE_AUTHOR_HASH_MISMATCH`, stop and verify the development
image. Never substitute another binary or relax the file checks.

## Prepare the installed base

Read the current state before an edit. On an unlocked owner device with a LiveOS-enabled development
APK, the APK already carries the matched split, original sources, link data and compiler. If the owner
has requested a live edit and the source tools are missing, run **one** `liveui/bootstrap` from the
trusted device shell while the normal React host is in front. This changes the running bundle and
enables automatic cuts for this first installation. No editor, model call or computer push is needed.
Do not bootstrap for a read-only request or to remove an owner's deliberate opt-out.

```sh
D=content://org.agentos.assistant.open-access
content call --uri "$D" --method liveui/status --arg '{}'
content call --uri "$D" --method liveui/bootstrap --arg '{}'
content call --uri content://org.agentos.agent.home-assistant --method livecap/runtime --arg '{}'
```

The only input is an empty object. The system determines the actual signed package. Do not supply a path,
key or manifest. The installed package pins the identity of the Assistant provider. Only the public
half of the device key crosses that boundary. Signing, A/B admission, watchdog and quarantine still apply.
A restart of the Broker can require the same command to confirm the host's existing enrollment again.

- Check the outer `ok` first. Wait for `ready:true` and `outcome:committed` or `existing`, then re-read
  `liveui/status`. Match `effectiveBuildId` to a delivered, committed `plan` and require `autoCutReady` on
  [the host](livecap-targets.md). `baseBuildId` identifies the factory lineage. The active build can
  already include an owner's edits. Repeating bootstrap must leave those changes and the rollback index intact.
- For `pending`, `ready:false` or a timeout, inspect both statuses. Keep the host visible and retry
  bootstrap after the matching commit if the kits are still absent. Never continue after a rollback,
  `rejected` or quarantine. For `HOTPATCH_DISABLED` or `HOTPATCH_AUTO_CUT_MISSING` respect the owner's choice.
- For `LIVE_BASE_HOST_NOT_STARTED` or `LIVE_BASE_HOST_UNAVAILABLE`, wait for the ordinary app to be ready.
  For `LIVE_BASE_HOST_UNTRUSTED`, check the running host and Broker versions. Keep the built-in fallback.
  For `LIVE_BASE_BUSY` or `HOTPATCH_INBOX_BUSY`, wait for the existing publisher and inspect again.
- `LIVE_BASE_MISSING` or an unsupported action can indicate an older host requiring the legacy signed deployment.
  For `LIVE_BASE_INVALID`, `LIVE_BASE_MISMATCH`, `LIVE_BASE_CONFLICT`, `LIVE_BASE_STATE_UNKNOWN`,
  `LIVE_BASE_IO` or a changed package, stop the edit and report the mismatch. Never erase slots or
  working files, bypass verification, sign a user-provided base or overwrite an existing publisher.
- This checks that code can be edited. Model access, the user's intended feature, target rendering and
  successful interaction still require separate checks.

### Repair after interrupted storage

For a broken installed kit, first check the current host with `livecap/runtime` and the Broker with
`hotpatch/status`. If this host is running a previously committed build from its own offline base and
the user requested recovery, the owner Agent may re-verify both packages and repair the immutable
compiler and linker copies using the installed signed APK. No key, path or source is accepted.

```sh
content call --uri content://org.agentos.assistant.open-access --method liveui/repair-kits --arg '{}'
```

This cannot initialize a blank phone, switch slots or replace the editable tree. A different base,
an unverified host, an unknown overlay or an inconsistent journal blocks recovery. Read `ready`,
`effectiveBuildId` and `repair`. `historyObjects` counts only missing or empty objects recovered from
the exact SHA-256 of the same path at the current revision. `workspaceReplaced` is false. A false
`workspaceMatchesHead` means uncommitted or damaged source still needs review. Do not use `apply`
on it. Inspect and export recoverable versions first. Only an explicit restoration request should
check out the known good revision. Existing uncommitted files are preserved in a draft. Nonempty
damaged objects must be inspected separately. Never guess content for an unmatched digest.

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

## Copy-paste: one full round

```sh
D=content://org.agentos.assistant.open-access
hp() { if [ "$#" -ge 2 ]; then content call --uri "$D" --method "$1" --arg "$2"; else content call --uri "$D" --method "$1"; fi; }

hp liveui/status                                              # require ready and applyPlanSchema = haipro.liveui-plan/1
hp liveui/list '{"prefix":"src/livehome"}'                    # result.files: [{path, size, state}]
hp liveui/read '{"path":"src/livehome/liveHomeTheme.ts"}'     # result.content, result.sha256

# Write: put the whole new file in a JSON body (content as a JSON string, \n for newlines, \" for quotes),
# with expectSha256 from the read. Write the body with your file tool, then pass the file:
#   req.json = {"path":"src/livehome/liveHomeTheme.ts","content":"…whole new file…","expectSha256":"<sha256 from read>"}
hp liveui/write "$(cat req.json)"                             # result.sha256, result.state = modified

hp liveui/apply '{"dryRun":true}'                             # inspect changed, plannedModules, removed and planDigest
# Replace <digest> with the 64 lowercase hex digits from this successful dry run, in the same caller context.
hp liveui/apply '{"summary":"桌面换成暖橙玻璃底板","expectedPlanDigest":"<digest>"}'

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

1. Check `liveui/status`. Follow [installed base preparation](#prepare-the-installed-base) if necessary.
2. Locate the actual source with `liveui/search` or list the directory with `liveui/list`.
3. Read the region with `liveui/slice`. Keep the returned full-file SHA-256. Use `liveui/read` when you need the whole file.
4. Use [literal edits](#small-context-edits) to change existing files. Create a module with `liveui/write`, passing
   `expectSha256:"absent"`, and import it from an existing file. For a full rewrite use the SHA from step 3.
   Multiple files may be prepared before a single apply. If an edit fails, inspect all existing drafts.
5. Preview and apply the reviewed workspace as described below. Send a `summary` and read `outcome`:
   - `committed`: the app slot committed. Verify the target separately. `firstFrameMs` is an estimate derived
     from commit timing (`firstFrameSource: "derived_commit_proxy"`). `compileMs`, `commitMs`, and `totalMs` are
     independent timing fields.
   - `compile_failed`: nothing was shipped. `errors: [{code, file, line, column, message}]`; fix and apply again.
   - `rolled_back`: the app could not start the build and went back by itself (`rolledBack: true`). The workspace
     still holds your edit: fix it, or `liveui/undo`. Applying the same broken bytes again is refused
     (`HOTPATCH_QUARANTINED`).
   - `pending`: delivery is awaiting a verdict. Poll `liveui/status` and keep editing your draft if needed.
   - `rejected`: the app refused to stage it (`code`); nothing changed.
   - `noop`: nothing differs from what is already live.
6. To go back: `liveui/undo` (one version back; `steps` for more), `liveui/checkout` (any version or tag, newer ones
   too), `liveui/revert` (factory UI, or `paths` for some files). All of them apply by themselves.

## Small context edits

Use the same trusted owner shell as above. These calls operate on the current editable workspace, which can
differ from both the running code and the factory source. Read the current draft before writing. For example,
locate a symbol, then read around its actual line. Substitute the path, line number, digest and unique source
text from your observations.

```sh
D=content://org.agentos.assistant.open-access
content call --uri "$D" --method liveui/search --arg '{"query":"QuickStarts","prefix":"src/chat","limit":4}'
content call --uri "$D" --method liveui/slice --arg '{"path":"src/chat/ChatSurfaces.tsx","start":24,"count":13,"maxBytes":2048}'
content call --uri "$D" --method liveui/edit --arg '{"path":"<existing file>","expectSha256":"<64 lowercase hex digits>","edits":[{"before":"<unique original text>","after":"<new text>"}]}'
```

- `search` is case-sensitive, literal and single-line. Use a nonempty query up to 128 UTF-8 bytes and an
  optional directory prefix. Results are ordered by path and line. Each matching line appears once.
  `clipped:true` denotes a snippet around the first match. `truncated:true` means more matches were omitted.
  Narrow the query or prefix for missing results. `limit` defaults to 8 and accepts 1–40.
- `slice` counts physical lines from 1, retaining their terminators. An empty file has zero lines and may
  be read at start 1. `start` defaults to 1. `count` defaults to 40 and accepts 1–200. While truncated,
  pass back both `nextStart` as `start` and `nextOffset` as `offset` (UTF-16 units within that line).
  Restart if the full-file `sha256` changed. Both reads accept `maxBytes` from 512 to 8192, default 4096.
  The budget applies to UTF-8 source text, excluding paths, other fields and JSON escaping.
- `edit` requires 1–32 pairs against a single original file and its SHA-256. Every `before` must be nonempty,
  unique and disjoint from all other matches. An empty `after` removes the matched text. Combined replacement
  inputs are limited to 32 KiB UTF-8, within the provider's 48,000-character JSON limit. The resulting file
  must fit the 512 KiB source limit. Validation is atomic per file. No edit can reference the output of
  another edit in the same batch. The resulting SHA-256 identifies the saved draft, `applied:false`.
  Only apply once you have reviewed the entire change set and checked the preview digest.

## Bind publication to a preview

Require `liveui/status.applyPlanSchema = haipro.liveui-plan/1` before relying on this option. Older brokers may ignore
unknown fields. An apply without `expectedPlanDigest` keeps the old behavior and may also publish concurrent edits.

- Call `liveui/apply {"dryRun":true}`. Only `checked` and `noop` return a `planDigest`. No signing, delivery or history
  move occurs. This checks compilation and imports. Linking, runtime health and actual screen output still need verification.
- Review **all** workspace differences from the baseline in `changed`, including existing drafts. `modules` lists files
  compiled for syntax checking. `plannedModules` lists the incremental replacements and `removed` the overlay removals.
  If either set contains unrelated edits, do not ship. Leave those edits intact. If both are empty, no cut is needed.
- On the same broker, send `{"expectedPlanDigest":"<digest>","summary":"…"}` to `liveui/apply`. If preview used
  `force:true`, repeat that flag. The broker checks the full source snapshot, compiler and kits, history head,
  effective build and rollback index, resolved module digests, planned replacements and removals, and the supplied
  conversation context. Both preview and checked apply re-resolve every edited module, including unchanged importers
  that may now refer to newly added or removed platform files.
  The digest is a state check. It grants no rights and does not reserve the workspace or identify a shell user.
- For `LIVE_UI_PLAN_STALE` or `HOTPATCH_REV_CONFLICT`, inspect the latest files and effective version and preview
  again. Never retry by dropping the guard. After a lost reply, read status and history before considering a retry.
  The digest provides no request deduplication.

## Versions (the owner's personal branch)

`liveui/history` and the `history` object in `liveui/status` separate the editing `head` from
`effectiveRev` / `effectiveBuildId` (confirmed app slot) and `pendingRev` / `pendingBuildId` (awaiting a verdict).
The head and each version's `isCurrent` refer to the source branch. Each revision's `outcome` describes
its original shipment. Use the effective fields after a rollback or checkout. A null revision means no known
mapping, for example a foreign build or pruned revision. `factory` identifies a known factory build.
Late verdicts never replace the workspace. `HOTPATCH_PENDING` blocks apply until the previous build settles.
For `HOTPATCH_REV_CONFLICT` re-read before applying. For `HOTPATCH_EFFECTIVE_UNKNOWN` check kit and slot.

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
| `liveui/status` | — | `{ready, problems, applyPlanSchema, kit:{baseBuildId, files, esbuild}, workspace:{modified, new, clean}, hotpatch:{…}, history:{head, revisions, tags}, roots}` |
| `liveui/list` | `prefix?`, `changed?` | `{files:[{path, size, state: same\|modified\|new}], baseBuildId}` |
| `liveui/search` | `query`, `prefix?`, `limit?`, `maxBytes?` | `{matches:[{path,line,text,clipped?}],truncated}` |
| `liveui/slice` | `path`, `start?`, `count?`, `maxBytes?`, `offset?` | `{path,sha256,start,totalLines,content,truncated,nextStart?,nextOffset?}` |
| `liveui/edit` | `path`, `expectSha256`, `edits:[{before,after}]` | `{path,sha256,size,state,applied:false}` |
| `liveui/read` | `path`, `baseline?` (the original) | `{path, content, sha256, size, state}` |
| `liveui/write` | `path`, `content` \| `delete: true` (new files only), `expectSha256?` | `{path, sha256, size, state}` |
| `liveui/apply` | `summary`, `waitMs?` (5000), `dryRun?`, `expectedPlanDigest?`, `force?` (recompile all changed files) | `{outcome, planDigest?, plannedModules?, revId, parentRevId, recorded, modules, removed, changed, compileMs, buildId, rollbackIndex, firstFrameMs?, rolledBack, errors?, code?, hint?}` |
| `liveui/history` | `limit?` (50) | `{head, factory:{baseBuildId, isCurrent}, revisions:[{revId, parentRevId, createdAtMs, kind: apply\|revert\|draft, summary, tags, isCurrent, changedFiles, files, buildId, sameBase}], tags:{name: revId}, workspace:{matchesHead, unapplied}}` (newest first) |
| `liveui/undo` | `steps?` (1), `waitMs?` | as apply, plus `from`, `to`, `head`, `draft`, `restored?` |
| `liveui/checkout` | `revId` (`"r12"` or `"factory"`) or `tag`, `rebase?`, `waitMs?` | as undo, plus `summary`, `tags` |
| `liveui/tag` | `name`, `revId?` (default: the current version), `delete?` | `{tag, revId, summary, movedFrom, tags}` |
| `liveui/export` | `revId?` / `tag?` (default: the current version), `content?` (true) | the fork manifest above |
| `liveui/revert` | `paths?` (default: every file → factory UI), `waitMs?` | as apply, plus `reverted` (recorded as a `revert` version) |
| `liveui/kit/install` | `path` (a liveui-kit.zip on the phone; the Mac's deploy does this) | `{baseBuildId, files, workspaceReset, archived, filled}` |

## Error codes

| Code | Meaning |
| --- | --- |
| `LIVE_UI_NO_KIT` | use the installed base when available, otherwise deployment requires a matching signed base and both tools |
| `LIVE_UI_KIT_INVALID` | the kit is damaged, or older than this broker (made for three folders, not all of `src/`): deploy again |
| `LIVE_UI_KIT_BASE_MISMATCH` | the app runs another base than the kits were made for: deploy again |
| `HOTPATCH_NOT_ENABLED`, `HOTPATCH_NO_KIT` | inspect host and configuration first, see the installed base section |
| `LIVE_UI_PATH_INVALID`, `LIVE_UI_PATH_OUTSIDE` | the path is not a plain source file under `src/` |
| `LIVE_UI_PATH_EXCLUDED` | a test, screenshot harness, native or package folder: not app source |
| `LIVE_UI_SYMLINK` | a symbolic link was found in the workspace or the history; nothing was read or written through it |
| `LIVE_UI_BASELINE_FILE` | a base file cannot be deleted; revert it instead |
| `LIVE_UI_SEARCH_TOO_WIDE` | over 16 MiB of source scanned, use a narrower directory prefix |
| `LIVE_UI_MATCH_MISSING`, `LIVE_UI_MATCH_AMBIGUOUS`, `LIVE_UI_EDITS_OVERLAP` | no batch was written. Reread the region and choose unique non-overlapping original fragments |
| `LIVE_UI_WRITE_CONFLICT` | the file changed since your read; read again |
| `LIVE_UI_PLAN_STALE` | the checked plan changed. No build was shipped. Review all changes before previewing again |
| `LIVE_UI_ARG_INVALID` | invalid argument, range, Unicode or unsupported field. Apply accepts only `summary`, `note`, `waitMs`, `dryRun`, `force`, `expectedPlanDigest`. Both flags must be JSON booleans. An expected digest requires 64 lowercase hex digits and cannot accompany a dry run |
| `LIVE_UI_OVERLAY_CONFLICT` | another writer may own the active overlay entry. Inspect the effective module and draft. Do not force an unguarded retry |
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
| `HOTPATCH_INBOX_BUSY`, `LIVE_UI_BUSY` | another push is waiting in the app's inbox / being shipped; retry in a few seconds |

`liveui/apply` answers `recorded: false` with `historyError` when the build went live but the version could not be
kept; tell the owner, the UI itself is fine.

Every apply goes through the hot patcher, so `evolve/undo`, `evolve/clean` and the Quick Settings tile **撤销改动**
undo it as well (the ledger records it as `external`); after such an undo, `liveui/status` shows the workspace still
holding your edit and `liveui/history` still names the version as current until you undo or check out with
`liveui/*`. Prefer `liveui/undo` for changes made here. A module another lane put in the overlay (`hotpatch/apply`) is
left alone by apply, undo and checkout; `liveui/revert` with no paths (the factory UI) clears it too.
