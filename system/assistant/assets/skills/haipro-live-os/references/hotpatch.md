# hotpatch/* — change TakuAgent's own UI on the phone

Read a first-party module, edit it, apply it. The broker links it, signs it with the phone's own key and hot-cuts
the app in place, usually in well under a second; no computer is involved. If the new code does not reach its first
commit within the 1.5 s trial deadline (a syntax error, a crash) the app rolls back by itself and the build is quarantined. If it runs but
looks wrong, undo it (below).

Each action is a `content call` on `content://org.agentos.assistant.open-access`, with the action as the method and its
flat JSON body as `--arg` (for example `content call --uri content://org.agentos.assistant.open-access --method
hotpatch/status`). See "How to call" in [../SKILL.md](../SKILL.md).

## Before editing

Read `hotpatch/status` and `liveui/status` first. `signerPresent` reports local signing material,
`trustInstalled` checks the corresponding public key and the whole configured trust file, and
`autoCut` checks the regular auto-cut marker and the host recovery switch. `enabled` requires all three. A failed enable may
leave a local signer. A clean restart or a successful enable alone cannot prove that the running
app has loaded those keys. The broker checks its own configured trust path, normally
`/system_ext/etc/haipro/hot-bundle-trust.json`. The app may also load APK or product anchors.
An enable response advises a restart when trust or the marker changed. A false `appRestartNeeded`
only means this call changed neither. `runtimeConfirmed:false` means that host startup still
requires independent verification. A busy response may be stale. Re-read it before planning a write.

`activationProblem` is null for a complete configuration. A missing kit, a different base, an
unconfirmed build, an unloaded host, or a missing provider can still prevent a cut. Verify the
host's active key ID and slot independently. With no installed kit, the empty effective overlay
has a null build ID. It cannot serve as a split base. Never replace a missing system trust file
with an unverified key, disable verification or erase a working slot to force a test.

## The loop

1. Find the module: `hotpatch/module/get` with `query` (a substring of the path) → `{modules: [path keys]}`.
2. Read it: `hotpatch/module/get` with `key` → `{key, source, origin}` (`origin`: `overlay` if already changed, else `kit`).
3. Edit `source` and send it back whole: `hotpatch/apply` with `modules: [{source}]` (several modules may go together).
4. Check `outcome`. A `committed` build has an app slot confirmation. Its `commitMs` measures the broker's
   observation of the commit. Verify the intended surface and action separately. A `rolled_back` build failed
   its trial or was quarantined later. For `rejected`, inspect `code`. For `pending`, poll the original receipt.

## Read the effective state

```sh
D=content://org.agentos.assistant.open-access
content call --uri "$D" --method hotpatch/status --arg '{"effectiveSnapshot":true}'
content call --uri "$D" --method hotpatch/status --arg '{"receiptBuildId":"hp-12-abcdef"}'
```

Use the actual build id returned by apply or reset. `effective` contains the committed slot's
`baseBuildId`, `buildId`, `rollbackIndex` and `overlaySha256`. During trial this is the last good slot.
Request `effectiveSnapshot:true` to include its `modules` map (source by path) in one read. With no kit or
overlay there is an empty map and a null build id. An unmappable slot yields `available:false`. If `busy:true`
or unavailable, retry status. The legacy `overlay` and `module/get` fields can include the candidate.
The top-level rollback index is the highest issued by this patcher, which may exceed the effective one.

`pendingBuildId` names an unsettled delivery. The latest 64 build receipts are kept across broker restarts.
A `receiptBuildId` lookup returns `receipt` or null. A later quarantine may change a committed receipt to
`rolled_back`. An unrelated or unkeyed rejection is ignored. A superseded build can become `dropped`.
Before writing, pass the effective build id as `expectedEffectiveBuildId` and its rollback index as
`expectedRollbackIndex` to guard against concurrent changes. A pending update blocks another shipment.
Only when explicitly restoring the factory UI, `hotpatch/reset` also accepts `supersedePendingBuildId` equal
to a stranded build id. The broker must see a committed app with no inbox delivery and no slot for that build.

To undo one module, `hotpatch/apply` with `remove: ["<path key>"]`. To drop every change, `hotpatch/reset`. When the
evolve ledger is installed, prefer `evolve/undo` / `evolve/clean` (they cover every lane).

## Module source format

```
// @module src/minusone/MinusOneFeedRoot.tsx
// @factory function(g,r,i,a,m,e,d)
// @deps ["node_modules/react/index.js","src/i18n/index.ts"]
"use strict";var t=r("node_modules/react/index.js"),n=r("src/i18n/index.ts");…
```

- The body is the production JavaScript Metro emitted (JSX and types are gone, it is minified). Change only what you
  need: string literals, colours, numbers, small expressions. Keep everything else byte for byte.
- A dependency is written by path: `r("<path key>")`, or `d["<path key>"]` where the map entry itself is passed.
  Use the parameter names from `@factory` (some modules have `_r` or `_d`). Add a dependency by writing a new
  `r("…")` with a path key that exists in the base or that you add in the same apply.
- Keep the `// @module`, `// @factory` and `// @deps` lines as they are. Newlines in the body are fine.
- A new first-party module (a path the base does not have) can be added; a new `node_modules/…` module cannot.
- `r("…")` inside a string, comment, template text or regular expression is just text.

## Actions

| Action | Input | Output |
| --- | --- | --- |
| `hotpatch/status` | `effectiveSnapshot?`, `receiptBuildId?` | `{enabled, key:{keyId}, kit:{baseBuildId, modules}, overlay:{keys, bytes, pending}, rollbackIndex, last}` |
| `hotpatch/enable` | — | `{keyId, trustInstalled, autoCut, appRestartNeeded}`: creates the device key, adds it to `/system_ext/etc/haipro/hot-bundle-trust.json`, creates `hot_slots/auto_cut`. Once per phone; restart TakuAgent once if `appRestartNeeded` |
| `hotpatch/kit/install` | `path` (an `evolve-kit.zip` on the phone) | `{baseBuildId, modules, linkTable}` |
| `hotpatch/module/get` | `key`, or `query` and optional `limit` | `{key, source, origin}` or `{modules, total}` |
| `hotpatch/apply` | `modules: [{source, key?}]`, `remove: [key]`, `note`, `waitMs` (default 5000) | `{buildId, baseBuildId, rollbackIndex, overlayBytes, modules, linkMicros, signMicros, deliverMs, outcome, phase, commitMs?, code?}` |
| `hotpatch/reset` | `waitMs` | same as apply, `overlayBytes: 0` |

`HOTPATCH_PENDING` means to check the named receipt. For `HOTPATCH_REV_CONFLICT`, re-read the effective
state and plan the edit again. `HOTPATCH_EFFECTIVE_UNKNOWN` means the app's committed slot cannot be mapped
to a local source set. Check the installed base and kit before proceeding.

Changes are cumulative: every apply ships all modules changed so far against the same base. A rolled-back or refused
build never becomes the base of the next one.

## Error codes

| Code | Meaning | What to do |
| --- | --- | --- |
| `HOTPATCH_NOT_ENABLED` | no device key yet | `hotpatch/enable` |
| `HOTPATCH_NO_KIT` | no evolve kit installed | ask the owner to run `haipro live hotpatch kit push` once |
| `HOTPATCH_BASE_MISSING`, `HOTPATCH_KIT_BASE_MISMATCH` | the app runs a different base than the kit | install the kit of the running base |
| `HOTPATCH_MODULE_HEADER` | first line is not `// @module <key>`, or a bad `@factory` / `@deps` | restore the header lines |
| `HOTPATCH_MODULE_UNBALANCED` | brackets, quotes, comments or template literals do not close | fix the edit |
| `HOTPATCH_DEP_UNKNOWN` | `r("…")` names a module that is neither in the base nor in this apply | fix the path key |
| `HOTPATCH_DEP_INDEX` | a numeric `d[N]` beyond the dependency list | write the dependency by path |
| `HOTPATCH_DEP_KEY_INVALID` | an escape or newline inside `r("…")` | plain path keys only |
| `HOTPATCH_NEW_VENDOR_MODULE` | a `node_modules/…` module the base lacks | needs a full build on the Mac |
| `HOTPATCH_REMOVE_UNKNOWN` | `remove` names a module that is not changed | check `hotpatch/status` |
| `HOTPATCH_INBOX_BUSY` | another push is waiting in the app's inbox | retry in a few seconds |
| `HOTPATCH_TRUST_MISSING`, `HOTPATCH_TRUST_INVALID`, `HOTPATCH_TRUST_UNAVAILABLE` | signing material exists but the configured trust file does not contain a usable device key, is invalid or cannot be read | preserve existing keys and report the missing configuration |
| `HOTPATCH_DISABLED` | host recovery switch active | keep the switch intact. Enable, apply and reset are unavailable |
| `HOTPATCH_AUTO_CUT_MISSING` | no regular auto-cut marker | automatic activation unavailable. Check the owner’s opt-in before changing it |
| `HOTPATCH_TRUST_MALFORMED`, `HOTPATCH_TRUST_WRITE_FAILED` | the system trust file cannot be merged | report it and read back status. A device key may already exist |
| `HOTPATCH_APP_MISSING` | TakuAgent's data directory is not there | report it |

## From the Mac

`scripts/haipro live hotpatch kit build --base <split build dir> --build-id <its signed build id>`, then
`kit push --zip …`, `enable`, `apply <file.module.js>`, `get`, `status`, `reset`. The Mac only triggers; linking and
signing happen on the phone.
