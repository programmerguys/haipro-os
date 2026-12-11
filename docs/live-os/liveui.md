# On-device self-evolve from source (`liveui/*`)

The phone's Agent changes the live desktop (`src/livehome`), the system apps (`src/liveapps`) and the control center
(`src/liveshell`) from their TypeScript source, compiles on the phone, signs with the phone's own key and hot-cuts the
app in place. The Mac mini is needed once per base build, to deploy two kits; after that no computer is involved.

## Pipeline

```
liveui/write  src/livehome/LiveHomeRoot.tsx            workspace  /data/haipro/evolve/liveui/workspace/src/…
liveui/apply
  ├─ diff workspace vs kit baseline (SHA-256)          only changed files; files back at baseline leave the overlay
  ├─ esbuild (pinned @esbuild/android-arm64 0.25.10)   one process, all changed files: TS/JSX → CommonJS, es2020
  ├─ LiveUiHermes                                      __copyProps loop → forEach; loop-captured let/const refused
  ├─ LiveUiCompiler.moduleSource                       require("<specifier>") → Metro path key → require(_$$_DEPS[i])
  └─ hotpatch/apply (OnDeviceHotPatchService, B3)      MicroLinker → OverlaySet → Ed25519 sign → hot_inbox → verdict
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
- Scoping: the app's Hermes compiles `let`/`const` without ES6 block scoping (`hermesc -Xes6-block-scoping` is off;
  the RN Babel preset lowers block scoping for Metro builds, esbuild cannot). A loop's `let`/`const` is then one slot
  of its function instead of one binding per iteration, so a closure made in the loop sees the last iteration. Node
  has block scoping, so the Node check above could not show it; the first Pixel 9 apply (2026-12-11, f2319dbd) did:
  esbuild's `__copyProps` helper (`for (let key of …)` with `get: () => from[key]`) behind every module's exports
  made every export of the overlay module read its last one (`tone` read `type`). `LiveUiHermes` rewrites that
  helper loop into a `forEach` (each key is a callback parameter) and refuses any remaining closure that reads a
  loop-scoped binding (`LIVE_UI_HERMES_LOOP_CAPTURE`, which also catches a helper the rewrite no longer matches).
  The host test checks both against the app's own `hermesc -dump-ir` (a block scope created inside a CFG cycle and
  read from another function), not against Node: the raw helper is caught, the shipped module is clean and its
  exports are each their own under Hermes scoping, the on-device scan agrees with hermesc on 14 loop fixtures, and
  on the real base all 27 modules have the helper rewritten, are clean for hermesc, keep their exports and compile
  in 50 ms (esbuild 17 ms; the scan itself is about 5 ms for all 27 on the host).

## Security model

| Threat | Guard |
| --- | --- |
| Path traversal / other files | `LiveUiWorkspace.checkPath`: plain segments only, no `.`/`..`/hidden/absolute/backslash/control, must start with one of the three roots and end in `.ts .tsx .js .jsx .json` |
| Symbolic-link escape | every component from the workspace root down is checked with `NOFOLLOW_LINKS`; writes go to a fresh `CREATE_NEW` temp file renamed over the target; snapshots refuse any link |
| A kit bringing its own compiler | the broker runs esbuild as root, so only the pinned SHA-256 (`LiveUiCompiler.ESBUILD_SHA256`) is accepted at install and re-checked when a broker opens the kit |
| Tampered kit | every source is listed with SHA-256 and size in `liveui-kit.json`; unlisted, missing, mismatched or zip-slip entries are refused and the installed kit is left as it was |
| Private key in Git | none exists: `hotpatch/enable` creates the Ed25519 key on the phone (`/data/haipro/evolve/keys`, 0600) and appends its public key to `/system_ext/etc/haipro/hot-bundle-trust.json`, keeping every key and field already there |
| Rollback / replay | rollback index = max(hot patcher's last, app `rollbackFloor`, slot a, slot b) + 1; bytes that crashed the app are quarantined by SHA-256 |
| Broken UI | `HotBundleWatchdog` rolls back without a first frame in 3 s; `liveui/revert`, `evolve/undo`, the rescue tile |

Storage under `/data/haipro/evolve/liveui/` is root-only (0700 directories, 0600 files, esbuild 0700).

## Deploy (Mac, once per base)

```
scripts/haipro live liveui deploy --serial 192.168.1.10:5555
```

Checks the running broker has `liveui/*`, builds the evolve kit and the live-UI kit for the base `npm run hotpush`
last put on that phone (`~/.cache/haipro-hotpush/<serial>/`, or `--base DIR --build-id ID`), pushes both, then
`hotpatch/kit/install`, `hotpatch/enable`, `liveui/kit/install`, `liveui/status`. `--serial` is required and must be
a wireless serial unless `--allow-usb` is given. The broker jar with `liveui/*` must be on the phone first
(`flavors/haipro/hotpush-wifi.sh` or OTA); deploy stops with `LIVE_UI_BROKER_MISSING` otherwise.

Edit from the Mac for testing: `scripts/haipro live liveui write|apply|revert|status --serial …`. On the phone the
Agent uses the actions in `system/assistant/assets/skills/haipro-live-os/references/liveui.md`.

## Tests

`bash system/assistant/test-liveos-liveui-host.sh` (Java host test with the real esbuild, the real hot patcher and
the simulated TakuAgent; `build-liveui-kit.test.cjs`; `test_liveos_liveui.py`). With
`HAIPRO_REAL_LIVEUI_KIT` / `HAIPRO_REAL_EVOLVE_KIT` (unpacked kits of one base) it also compiles and links the real
live UI.

## Open for the device round

- esbuild exec from `/data/haipro/evolve` under the ROM's SELinux (broker runs as `u:r:su:s0`); spawn time on the
  Pixel 9 against the 500 ms budget.
- An in-place cut while the live desktop is the foreground (`firstFrameMs`), with the screen on (a held first frame
  parks the build as `pending`).
- One specifier with two Metro targets by import kind (`import` vs `require` conditions) cannot be represented; the
  kit build refuses it (none in `live-c15d0827`).
