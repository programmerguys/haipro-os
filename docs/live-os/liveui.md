# On-device self-evolve from source (`liveui/*`)

The phone's Agent changes any screen of TakuAgent from its TypeScript source: the whole `src/` tree (the live desktop
`src/livehome`, the control center `src/liveshell`, the lock canvas and system tools `src/liveapps`, the -1 page chat
`src/components/AgentChatScreen.tsx`, Fusion, every component, screen, hook and the theme). It compiles on the phone,
signs with the phone's own key and hot-cuts the app in place, and keeps every version that went live on the owner's
personal branch (`liveui/history`, `undo`, `checkout`, `tag`, `export`). The Mac mini is needed once per base build,
to deploy two kits; after that no computer is involved.

Until 2026-12 only `src/livehome`, `src/liveapps` and `src/liveshell` were editable; a kit built for those three
folders is refused by a newer broker (`LIVE_UI_KIT_INVALID`, "deploy again").

## Pipeline

```
liveui/write  src/components/AgentChatScreen.tsx       workspace  /data/haipro/evolve/liveui/workspace/src/…
liveui/apply  {summary}
  ├─ diff workspace vs kit baseline (SHA-256)          only changed files; files back at baseline leave the overlay
  ├─ esbuild (pinned @esbuild/android-arm64 0.25.10)   one process, all changed files: TS/JSX → CommonJS, es2020,
  │                                                    import() lowered to require
  ├─ LiveUiHermes                                      __copyProps loop → forEach; every other loop whose let/const a
  │                                                    closure captures → one arrow call per iteration (Babel's way)
  ├─ LiveUiCompiler.moduleSource                       require("<specifier>") → Metro path key → require(_$$_DEPS[i]);
  │                                                    a factory parameter the module declares (global) is renamed
  ├─ hotpatch/apply (OnDeviceHotPatchService, B3)      MicroLinker → OverlaySet → Ed25519 sign → hot_inbox → verdict
  └─ LiveUiHistory (committed / pending)               version rN {summary, changedFiles, tree → objects, buildId}
```

`liveui/*` owns only the source side and goes through `LiveOsFamilies.dispatch("hotpatch/…")`, so there is one hot
patcher, one lock, one rollback index, one quarantine and one ledger view. Nothing about signing, trust, inbox
delivery or rollback is new code.

### Compatibility with the Metro base

- Module shape: `__d(function(global,require,_$$_IMPORT_DEFAULT,_$$_IMPORT_ALL,module,exports,_$$_DEPS){…},id,[deps])`,
  Metro's seven factory parameters named the way esbuild's CommonJS output uses them. esbuild marks exports
  `__esModule`, which is what Metro's interop in untouched base modules expects.
- Resolution mirrors Metro for this app (`LiveUiCompiler.resolve` ≡ `build-liveui-kit.cjs`): relative imports try
  exact, then per source extension `.android.ext` / `.native.ext` / `.ext`, then `/index`; bare imports use the kit's
  `resolve` map (packages the base bundles, with Metro's `import`/`require` export conditions). The kit build proves
  the rules against the dependencies Metro recorded for every editable file and fails on any disagreement.
- Checked on the real base `live-c15d0827` (2026-12-11, host): all 27 editable files compile (36 ms, esbuild 20 ms)
  and link against the real 1,961-entry link table (4.6 ms); base `vendor.js` + `app.js` + the on-device overlay
  compile with `hermesc -O`; and Metro's own `require.js` runtime in Node gives identical exports (128 exports,
  9 modules) for Metro-only, esbuild-deps-under-Metro-consumers, the reverse, and all-esbuild.
- The whole `src/` on the same base (2026-12-12, host): the kit holds all 368 editable base modules, and its build
  checked 1,632 imports against Metro's recorded dependencies with no disagreement. 15 checkout files the base does
  not bundle (a `.web.tsx` screen, dev probes, newer files) are left out and listed as `notInBase`. All 368 compile in
  303 ms (esbuild 71 ms) and link in 26 ms. hermesc's IR finds no per-iteration capture in any of them, and each keeps
  its exports. `vendor.js` + `app.js` + the 368-module overlay (3.5 MB) compile with the app's `hermesc -O`. The
  checkout's 383 files compile in 434 ms on every test run (`LiveUiHostTest.realSource`).
- Scoping: the app's Hermes compiles `let`/`const` without ES6 block scoping (`hermesc -Xes6-block-scoping` is off;
  the RN Babel preset lowers block scoping for Metro builds, esbuild cannot). A loop's `let`/`const` is then one slot
  of its function instead of one binding per iteration, so a closure made in the loop sees the last iteration. Node
  has block scoping, so the Node check above could not show it; the first Pixel 9 apply (2026-12-11, f2319dbd) did:
  esbuild's `__copyProps` helper (`for (let key of …)` with `get: () => from[key]`) behind every module's exports
  made every export of the overlay module read its last one (`tone` read `type`). `LiveUiHermes` rewrites that
  helper loop into a `forEach` (each key is a callback parameter). With all of `src/` editable, 18 more files had such
  loops: an `onPress` built in a `for (let value …)`, async progress callbacks, `.find(x => …)` inside loops, and the
  helper itself printed with renamed locals (`to2`) in modules that declare their own `to`. `LiveUiHermes.lowerLoops`
  gives each such loop the same treatment Babel gives it for the base: the body becomes an arrow called once per
  iteration (async and awaited when the body awaits), with captured head bindings passed in. `break`/`continue`
  become `return 0`/`return 1` and an enclosing `return` becomes `return {v}`, re-dispatched after the call. A
  classic-for counter that the body moves is carried back out through `try/finally`. It refuses only what it cannot
  lower: a jump to an outer label, `yield`, or a `var` in the body (`LIVE_UI_HERMES_LOOP_CAPTURE`).
  The host test checks both against the app's own `hermesc -dump-ir` (a block scope created inside a CFG cycle and
  read from another function), not against Node: the raw helper is caught, the shipped module is clean and its
  exports are each their own under Hermes scoping, the on-device scan agrees with hermesc on 14 loop fixtures (all
  now ship lowered and clean), and 13 lowering cases (break/continue/return, switch, outer labels, while/do, await,
  `this`/`arguments`, destructured heads, a moved counter, the renamed helper) run in Node with Hermes' scoping
  (let/const as var) and give the same answer as the source under the language's scoping.
- Module scope: `src/model/genuiCompose.ts` declares `const global = globalThis`, which Hermes refuses beside a
  `global` factory parameter (Babel's `var` may redeclare it). `LiveUiCompiler.factoryFor` renames a parameter the
  module declares at its top level (`_$$_SHADOWED_global`). Nothing can read that parameter, because the module's own
  declaration shadows it. MicroLinker takes any seven distinct parameter names.
- `import()` (`src/native/voice.ts`: `await import('expo-router')`) is lowered by esbuild
  (`--supported:dynamic-import=false`) to `Promise.resolve().then(() => require(…))`; Hermes cannot parse `import()`.

## Security model

| Threat | Guard |
| --- | --- |
| Path traversal / other files | `LiveUiWorkspace.checkPath`: plain segments only, no `.`/`..`/hidden/absolute/backslash/control, must start with `src/` and end in `.ts .tsx .js .jsx .json`; never `node_modules/`, `android/`, `ios/`, `__tests__/`, `__mocks__/`, `__fixtures__/`, `shots/` or a `*.test.*`/`*.spec.*` file (`LIVE_UI_PATH_EXCLUDED`) |
| Symbolic-link escape | every component from the workspace root down is checked with `NOFOLLOW_LINKS`; writes go to a fresh `CREATE_NEW` temp file renamed over the target; snapshots refuse any link; the history directory, its objects directory and `index.json` are refused when linked |
| Damaged history | objects are named by their SHA-256 and checked on every read (`LIVE_UI_HISTORY_DAMAGED`); a corrupt `index.json` is kept aside (`index.json.damaged-<ms>`) and the history starts afresh; the workspace and the live app are untouched |
| A kit bringing its own compiler | the broker runs esbuild as root, so only the pinned SHA-256 (`LiveUiCompiler.ESBUILD_SHA256`) is accepted at install and re-checked when a broker opens the kit |
| Tampered kit | every source is listed with SHA-256 and size in `liveui-kit.json`; unlisted, missing, mismatched or zip-slip entries are refused and the installed kit is left as it was |
| Private key in Git | none exists: `hotpatch/enable` creates the Ed25519 key on the phone (`/data/haipro/evolve/keys`, 0600) and appends its public key to `/system_ext/etc/haipro/hot-bundle-trust.json`, keeping every key and field already there |
| Rollback / replay | rollback index = max(hot patcher's last, app `rollbackFloor`, slot a, slot b) + 1; bytes that crashed the app are quarantined by SHA-256 |
| Broken UI | `HotBundleWatchdog` rolls back without a first frame in 1.5 s; `liveui/revert`, `evolve/undo`, the rescue tile |

Storage under `/data/haipro/evolve/liveui/` is root-only (0700 directories, 0600 files, esbuild 0700).

## Personal branch (`LiveUiHistory`)

```
/data/haipro/evolve/liveui/history/
  index.json          {schema:"haipro.liveui-history/1", head, nextSeq, tags:{name: revId},
                       revs:[{revId, parentRevId, createdAtMs, kind, summary, baseBuildId, buildId, outcome,
                              tree:{path: sha256}, changedFiles}]}
  objects/<sha256>    one file's bytes, written once (CREATE_NEW + rename), checked on read
```

- A version is the whole UI state as its difference from the kit baseline (`tree`), so the factory UI is the empty
  tree and `head: null` (`"factory"` in answers). `liveui/apply` and `liveui/revert` record one when the build goes
  live (`committed` or `pending`), with the agent's `summary`; a no-op that finds the workspace already live but
  unrecorded (edits from before this history existed) records it once.
- `liveui/undo` walks `parentRevId`; `liveui/checkout` jumps to any `revId`, tag or `"factory"`. Both write the
  version into the workspace and run the normal apply (no new version). The head moves only if it goes live;
  otherwise the workspace is put back (`restored: true`), also when the call throws. Unapplied edits are first kept
  as a `draft` version.
- Ownership: apply/undo/checkout remove from the overlay only modules this family shipped (`state.json` `applied`).
  A module another lane put there (`hotpatch/apply`) stays; going to the factory UI (`liveui/revert` with no paths, or
  a version with an empty tree) clears every source module.
- Limits: the newest 30 untagged versions (with the head), tagged ones forever, at most 64 MB of objects (oldest
  untagged dropped first); children of a dropped version are re-parented to its parent, and unreferenced objects are
  deleted. A recording failure never fails a build that went live (`recorded: false`, `historyError`).
- A new base build resets the head to its factory UI; old versions stay listed (`sameBase: false`) and
  `checkout {rebase: true}` writes their files over the new base.
- `liveui/export` is the portable form (`haipro.liveui-fork/1`: base, lineage, files with content and baseline
  digests), meant for a later per-owner cloud fork, restoring onto a new phone, and sharing.

## Deploy (Mac, once per base)

```
scripts/haipro live liveui deploy --serial 192.168.1.10:5555
```

Checks the running broker has `liveui/*`, builds the evolve kit and the live-UI kit for the base `npm run hotpush`
last put on that phone (`~/.cache/haipro-hotpush/<serial>/`, or `--base DIR --build-id ID`), pushes both, then
`hotpatch/kit/install`, `hotpatch/enable`, `liveui/kit/install`, `liveui/status`. `--serial` is required and must be
a wireless serial unless `--allow-usb` is given. The broker jar with `liveui/*` must be on the phone first
(`flavors/haipro/hotpush-wifi.sh` or OTA); deploy stops with `LIVE_UI_BROKER_MISSING` otherwise.

Edit from the Mac for testing: `scripts/haipro live liveui write|apply|revert|status|history|undo|checkout|tag|export
--serial …`. On the phone the Agent uses the actions in
`system/assistant/assets/skills/haipro-live-os/references/liveui.md`.

## Tests

`bash system/assistant/test-liveos-liveui-host.sh`: the Java host test with the real esbuild, the real hot patcher
and the simulated TakuAgent. It covers path rules, symbolic links, the kit, the compiler, Hermes lowering checked
against hermesc and Node, the whole `src/` of the checkout, and the history lifecycle in `LiveUiHistoryHostTest`. The
script also runs `build-liveui-kit.test.cjs` and `test_liveos_liveui.py`. With `HAIPRO_REAL_LIVEUI_KIT` /
`HAIPRO_REAL_EVOLVE_KIT` (unpacked kits of one base) it also compiles, checks with hermesc, and links every editable
module of that base. `HAIPRO_REAL_OVERLAY_OUT` writes that overlay for a `hermesc -O` run.

## Open for the device round

- esbuild exec from `/data/haipro/evolve` under the ROM's SELinux (broker runs as `u:r:su:s0`); spawn time on the
  Pixel 9 against the 500 ms budget.
- An in-place cut while the live desktop is the foreground (`firstFrameMs`), with the screen on (a held first frame
  parks the build as `pending`).
- One specifier with two Metro targets by import kind (`import` vs `require` conditions) cannot be represented; the
  kit build refuses it (none in `live-c15d0827`, whole `src/` included).
- The wider kit (368 sources instead of 27, ~3 MB more) on the device: `liveui/kit/install` time, and `liveui/apply`
  hashing the whole workspace (3.2 MB) on every call.
- `liveui/undo` / `checkout` on the Pixel 9: the hot cut of a version that touches the -1 chat while it is open.
