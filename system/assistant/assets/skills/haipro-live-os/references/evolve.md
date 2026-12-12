# evolve/*

The evolve ledger: one history over every live lane (policy tables, TakuAgent UI modules, SystemUI / Launcher3
APKs, rule bundles). Every change you make through it can be undone in one step, and the phone can always go back
to clean. Each action is a `content call` on the open-access provider, with the action as the method and its flat
fields as `--arg` (see "How to call" in [../SKILL.md](../SKILL.md)):
`content call --uri content://org.agentos.assistant.open-access --method evolve/undo --arg '{"n":1}'`.

## What the owner says → what you call

| Owner says | Call |
| --- | --- |
| 撤销刚才的改动 / undo that / 改坏了 | `evolve/undo` |
| 撤销最近三次改动 | `evolve/undo` `{"n": 3}` |
| 全部恢复 / 回到干净状态 / back to clean | `evolve/clean` |
| 回到昨天那个版本 | `evolve/log`, pick the commit, `evolve/checkout` `{"commit": "<id or seq>"}` |
| 我改过什么 / what did you change | `evolve/log`, then `evolve/show` for detail |

Undo and clean never delete history: they add a commit. So an undo can itself be undone (`evolve/undo` right
after `evolve/clean` brings everything back), and `evolve/checkout` reaches any earlier state.

Prefer `evolve/commit` over calling `policy/put`, `hotpatch/apply` or `shell/cut` directly when the owner may want
to undo. A direct call still works; the ledger notices it on its next check and records it (actor `external`),
so it can be undone too, but it is not described by your message.

## Actions

| Action | Fields | Answer |
| --- | --- | --- |
| `evolve/status` | — | `head`, `seq`, `inSync`, `readonly` (+ `readonlyReason`), `clean`, `good`, `state` (per lane: units that differ from clean), `lanes` (per lane: `available`, `drift`) |
| `evolve/log` | `limit?` (20, max 200) | `commits`: `{id, seq, atMs, actor, kind, message, outcome, changes, lanes}` newest first |
| `evolve/show` | `commit?` (HEAD) | the commit with each change's `beforeContent` / `afterContent` (`{text, size}`, text cut at 16 KB; APKs give size only) |
| `evolve/diff` | `a`, `b?` (HEAD) | `changes: [{lane, unit, before, after}]`, `same` |
| `evolve/commit` | `message`, `changes: [{lane, unit, content \| path}]`, `waitMs?` (5000) | `outcome`, `commit`, `seq`, `changes`, `health` (per lane), `micros` |
| `evolve/undo` | `n?` (1) | as commit; `noop: true` when nothing would change |
| `evolve/checkout` | `commit` | as commit |
| `evolve/clean` | — | as commit |

A commit ref is a full id, a 7+ hex prefix, a sequence number (`17`), `HEAD`, `HEAD~2`, `clean` or `good`.

### Changes

| `lane` | `unit` | `content` |
| --- | --- | --- |
| `policy` | table id, e.g. `home.minusone.ime-focus` | the table object (`haipro.policy/1`; leave out `bus`, its `id` must equal `unit`) |
| `overlay` | module path key, e.g. `src/minusone/MinusOneFeedRoot.tsx` | the module source text (read it with `hotpatch/module/get`) |
| `rules` | bundle file name, e.g. `triggers` or `triggers.json` | the bundle object |
| `shell` | `systemui` or `launcher` | not allowed: give `path` to an APK on the phone |

`content: null` means "back to built in": the table's built-in version, the module's base version, the golden APK,
or no such bundle. `path` (an absolute file on the phone) works for every lane and is required for `shell`.

### Outcomes

- `committed`: the changed lanes confirmed activation. This does not prove a specific view rendered or responded.
- `pending`: a lane has no matching activation receipt yet. No later lane is started and no candidate becomes HEAD.
  Check `evolve/status` for `pending.operationId` and `pending.health`. The broker rechecks on boot and in the
  background. When the operation leaves pending, look up its `operationId` in `evolve/log` and inspect that commit
  with `evolve/show`. Do not issue the same change a second time. A requested clean supersedes the continuation.
  A pending clean can return `EVOLVE_CLEAN_PENDING` until the in-flight write has a verdict. While pending,
  `evolve/status.state` is the last checked-in state and `inSync` is false.
- `reverted` (commit only): a lane rolled itself back (its watchdog, or a refusal), so every lane that had already
  applied was put back too, newest first. The device is where it was before; the attempt is in the log with
  `outcome: "reverted"` and `code` naming the lane. Tell the owner what failed; do not retry blindly.
- `partial`: some lanes moved and some could not (undo, checkout and clean move each lane on its own, so a rescue
  still does what it can; `unavailable` lists lanes not on this phone yet). For a commit it means a lane could not
  be put back; `evolve/status` shows what runs now.
- `noop`: already there.

The answer may carry `reconciled`: right after applying, the ledger saw a lane drift (usually a watchdog rollback a
moment later) and recorded it.

## The ledger follows the phone, never the other way round

On broker start, before every change and after every change, the ledger compares its HEAD with what each lane
reports and records any difference as a commit with `kind: "auto"`: actor `auto-revert` when the lane went back to
a value the ledger already knew (a watchdog rollback), `external` otherwise (someone changed the lane directly). It
never re-applies HEAD over such a change. `evolve/status` shows a pending difference as `inSync: false` with
`drift` per lane.

`evolve/undo` skips `auto-revert` records: if the last change was already rolled back by its lane, undo goes one
change further back instead of re-applying the broken one.

## Rescue without the chat

If the change broke the chat itself, the owner cannot ask you. The phone has three ways around the live layer:

- The Quick Settings tile **撤销改动** (`EvolveRescueTileService`): tap = `evolve/undo`, long-press = `evolve/clean`.
- adb: `scripts/haipro live evolve undo` / `clean` / `status` (`flavors/haipro/liveos/cli/evolve.py`).
- Three boots in a row that do not finish: the boot guard returns the shells to golden and the next broker start
  runs `evolve/clean`.

## Errors

| Code | Meaning |
| --- | --- |
| `LIVE_FAMILY_UNAVAILABLE` | the ledger is not installed on this phone. Say so and stop. |
| `EVOLVE_LANE_UNAVAILABLE:<lane>` | a commit needs a lane this phone does not have yet (its PR is not installed, or no shell guard). Nothing was changed. |
| `EVOLVE_PENDING` | An earlier mutation is awaiting a verdict. Query status and log before changing anything further. |
| `EVOLVE_PENDING_CORRUPT` / `EVOLVE_PENDING_STALE` | The saved operation is damaged or refers to a different HEAD. No replay. Use explicit clean only to request recovery. |
| `EVOLVE_NOTHING_TO_UNDO` | already at the first state |
| `EVOLVE_LEDGER_READONLY:<reason>` | the ledger's files are damaged; history is read-only. `evolve/clean` still works (it then writes no commit). Moving `/data/haipro/evolve` aside and restarting the broker starts a fresh ledger. |
| `EVOLVE_LEDGER_STARTING` | the broker is still opening the ledger; try again in a few seconds |
| `EVOLVE_CHANGE_INVALID:<i>:<why>` | change `i` is malformed (`lane`, `unit`, `content`, `json`, `id-mismatch`, `duplicate`, `shell-needs-path`, `too-large`) |
| `EVOLVE_PATH_MISSING:<path>` | `path` is not a regular file on the phone |
| `EVOLVE_COMMIT_NOT_FOUND`, `EVOLVE_COMMIT_AMBIGUOUS` | bad commit ref |
| `EVOLVE_OBJECT_CORRUPT:<id>`, `EVOLVE_OBJECT_MISSING:<id>` | a stored content failed its SHA-256 check or is gone |
| `EVOLVE_OVERLAY_BASE_MISMATCH` | the modules were written for another base build (the app was updated); only `content: null` / clean works for them |

Lane codes pass through in `code` and `health`: `POLICY_*` from the policy bus, `EVOLVE_OVERLAY_ROLLED_BACK`,
`EVOLVE_SHELL_*` (see [shell.md](shell.md)), `EVOLVE_RULES_REFUSED:<bundle code>:<file>`.

## Storage

`/data/haipro/evolve/`: `HEAD`, `refs/clean` (the genesis commit), `refs/good` (newest all-committed commit),
`pending.json` (checksummed in-flight intent and lane cursor when present),
`objects/` (content-addressed by SHA-256: tables, module sources, bundles, APKs, commits), `journal.ndjson`,
`inbox/` + `outbox/` (adb). Every commit carries the full state, so checkout never replays history. Stored APKs are
never collected yet; each shell commit adds its APK's size.
