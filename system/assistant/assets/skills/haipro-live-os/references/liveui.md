# liveui/* — change the live desktop and system apps from source, on the phone

The phone keeps its own copy of the TypeScript source of the live desktop (`src/livehome/`), the system apps
(`src/liveapps/`: calculator, clock, files, settings, lock canvas) and the control center (`src/liveshell/`). Edit
those files and apply: the broker compiles them on the phone (esbuild, ~20–50 ms), links them against the running
base, signs the build with the phone's own key and hot-cuts the app in place (about a third of a second). No
computer is involved. If the new code does not reach its first frame within 3 s the app goes back to the previous
build by itself. If it runs but looks wrong, revert.

Prefer this family over `hotpatch/*` for anything under those three folders: you work on the real `.tsx` source, not
on minified output. Everything else (the -1 page, the chat) is still `hotpatch/*`.

Each action is a `content call` on `content://org.agentos.assistant.open-access`, with the action as the method and its
flat JSON body as `--arg`. See "How to call" in [../SKILL.md](../SKILL.md) for the answer shape.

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
hp liveui/apply '{"note":"暖橙玻璃底板"}'                       # result.outcome = committed → live now
hp liveui/revert '{"paths":["src/livehome/liveHomeTheme.ts"]}' # undo this file (applies by itself)
hp liveui/revert                                              # undo every file back to the base
```

A `liveui/read` answer over 256 KB comes as `resultUri`; read it with `content read --uri <resultUri>`.

## The loop

1. `liveui/status` → `ready` must be true. If not, `problems` says what is missing (tell the owner; the setup is
   `haipro live liveui deploy --serial <phone>` on the Mac, once per base build).
2. Find the file: `liveui/list` (`prefix: "src/livehome"`) → `files: [{path, size, state}]`.
3. Read it: `liveui/read` with `path` → `{content, sha256, state}`.
4. Write the whole new file back: `liveui/write` with `path`, `content` (and `expectSha256` from the read, so a
   concurrent change is not overwritten). Several files may be written before one apply. A new file in one of the
   three folders is fine (import it from an existing one).
5. `liveui/apply` → read `outcome`:
   - `committed`: live now. `firstFrameMs` is delivery → first frame; `compileMs`, `commitMs`, `totalMs` too.
   - `compile_failed`: nothing was shipped. `errors: [{code, file, line, column, message}]`; fix and apply again.
   - `rolled_back`: the app could not start the build and went back by itself (`rolledBack: true`). The workspace
     still holds your edit: fix it, or `liveui/revert`. Applying the same broken bytes again is refused
     (`HOTPATCH_QUARANTINED`).
   - `pending`: the app was not running or the screen is off; it takes the build on its next start.
   - `rejected`: the app refused to stage it (`code`); nothing changed.
   - `noop`: nothing differs from what is already live.
6. To undo: `liveui/revert` with `paths: [...]` (those files back to the base), or with no `paths` (every file back
   to the base: the app returns to its original build in place). Revert applies by itself.

`liveui/apply` with `dryRun: true` compiles and checks imports without shipping anything.

## What the source may do

- Any TypeScript / TSX that esbuild understands (types are stripped, not checked: keep them right anyway).
- Import another file next to it (`./x`, `../livehome/y`), any first-party module the app already has
  (`../i18n`, `../native/hotBundle`, `../theme`), or a package the app already bundles (`react`, `react-native`,
  `react-native-svg`, `expo-haptics`, …). A package the app does not bundle is `LIVE_UI_IMPORT_UNRESOLVED`: that
  needs a full build on the Mac.
- No closure inside a loop that reads a `let`/`const` of that loop (`for (const item of items) rows.push(() =>
  pick(item))`): the phone's Hermes keeps one binding for the whole loop, so every such closure would see the last
  item. It is refused as `LIVE_UI_HERMES_LOOP_CAPTURE`, even when the callback runs at once (`.find(x => x === item)`).
  Write the loop as `items.forEach((item) => …)` / `.map(…)`, or pass the value in as a parameter.
- Only `.ts`, `.tsx`, `.js`, `.jsx`, `.json` under `src/livehome/`, `src/liveapps/`, `src/liveshell/`. Anything
  else (`..`, absolute paths, other folders, hidden files, symbolic links) is refused.

## Actions

| Action | Input | Output |
| --- | --- | --- |
| `liveui/status` | — | `{ready, problems, kit:{baseBuildId, files, esbuild}, workspace:{modified, new, clean}, hotpatch:{enabled, kitBaseBuildId, overlay, rollbackIndex, last}, roots}` |
| `liveui/list` | `prefix?`, `changed?` | `{files:[{path, size, state: same\|modified\|new}], baseBuildId}` |
| `liveui/read` | `path`, `baseline?` (the original) | `{path, content, sha256, size, state}` |
| `liveui/write` | `path`, `content` \| `delete: true` (new files only), `expectSha256?` | `{path, sha256, size, state}` |
| `liveui/apply` | `waitMs?` (5000), `note?`, `dryRun?`, `force?` (recompile all changed files) | `{outcome, modules, removed, changed, compileMs, esbuildMs, buildId, rollbackIndex, overlayBytes, commitMs?, firstFrameMs?, rolledBack, errors?, code?, hint?}` |
| `liveui/revert` | `paths?`, `waitMs?` | as apply, plus `reverted` |
| `liveui/kit/install` | `path` (a liveui-kit.zip on the phone; the Mac's deploy does this) | `{baseBuildId, files, workspaceReset, archived}` |

## Error codes

| Code | Meaning |
| --- | --- |
| `LIVE_UI_NO_KIT` | not set up on this phone yet: `haipro live liveui deploy --serial …` on the Mac |
| `LIVE_UI_KIT_BASE_MISMATCH` | the app runs another base than the kits were made for: deploy again |
| `HOTPATCH_NOT_ENABLED`, `HOTPATCH_NO_KIT` | the hot patcher underneath is not set up: deploy again |
| `LIVE_UI_PATH_INVALID`, `LIVE_UI_PATH_OUTSIDE` | the path is not a plain file under the three folders |
| `LIVE_UI_SYMLINK` | a symbolic link was found in the workspace; nothing was read or written through it |
| `LIVE_UI_BASELINE_FILE` | a base file cannot be deleted; revert it instead |
| `LIVE_UI_WRITE_CONFLICT` | the file changed since your read; read again |
| `LIVE_UI_FILE_TOO_LARGE`, `LIVE_UI_NOT_TEXT` | over 512 KB / not UTF-8 |
| `LIVE_UI_HERMES_LOOP_CAPTURE` | a function made in a loop reads that loop's `let`/`const`; use `.forEach`/`.map` (see above) |
| `HOTPATCH_QUARANTINED` | these exact bytes crashed the app before; change them |
| `HOTPATCH_DEP_UNKNOWN` | a module still imports a new file you reverted or deleted; revert the importer too |
| `HOTPATCH_INBOX_BUSY`, `LIVE_UI_BUSY` | another push is waiting in the app's inbox / being shipped; retry in a few seconds |

Every apply goes through the hot patcher, so `evolve/undo`, `evolve/clean` and the Quick Settings tile **撤销改动**
undo it as well (the ledger records it as `external`); after such an undo, `liveui/status` shows the workspace still
holding your edit until you revert it.
