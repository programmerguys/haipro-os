# shell/*

Swap the SystemUI or Launcher3 APK on the running phone with one process restart, guarded on the phone itself.
The phone cannot build these APKs: you get one from elsewhere (a build machine, another device over Taku Connect)
and put it on the phone first. To change shell *behaviour* without an APK, use policy tables instead
([policy.md](policy.md)).

Every action is a thin wrapper over the on-device guard `/system_ext/bin/haipro-shell-guard`, which does the swap,
watches the new process and rolls back on its own: no new process within 5 s, the process restarting again, or its
probe failing within 3 s puts the previous APK back (then the golden copy, then a soft restart). A rolled-back APK
is quarantined and refused next time.

**For an undoable change use `evolve/commit` with `lane: "shell"` and `path`** ([evolve.md](evolve.md)); then
`evolve/undo` or the rescue tile can bring the old APK back. A cut made here directly is recorded by the ledger as
an `external` change on its next check.

## Actions

| Action | Fields | Answer |
| --- | --- | --- |
| `shell/units` | — | `units: [{unit, package, active, goldenSha, captured, pending}]`, `bootAttempts`, `evolveCleanRequested` |
| `shell/status` | `unit?`, `id?` (with `unit`) | the guard's status line; with `id`, `{done, result}` for a detached cut |
| `shell/stage` | `unit`, `path`, `sha256?` | `{staged, sha256, cert}`; `sha256` is computed when absent |
| `shell/cut` | `unit`, `class?` (`code-only` \| `res-drift` \| `manifest`), `detach?` | the guard's result: `outcome` (`committed`, `rolled_back_prev`, `rolled_back_golden`), `reason`, `exit`, timings (`swapMs`, `restartMs`, `probeMs`, `totalMs`), `pidBefore`, `pidAfter` |
| `shell/rollback` | `unit`, `to` (`prev` \| `golden`) | as cut |

Units: `systemui` (`com.android.systemui`), `launcher` (`com.android.launcher3`). A unit must have its golden copy
captured first (`haipro live shell golden` over adb, PR A4); otherwise the guard answers `SHELL_NO_GOLDEN`.

Flow: `shell/stage` → `shell/cut`. A synchronous cut blocks for the whole trial (about 15 s: start plus a 10 s
commit window). With `detach: true` it returns `{detached, id}` at once; poll `shell/status {unit, id}` until
`done`.

`class` comes from comparing the APK with the golden one (`haipro live shell diff` on the Mac): `code-only` restarts
one process; `res-drift` also re-binds the unit's resource overlays; `manifest` needs a soft restart (`stop && start`,
every app restarts). If you do not know, do not guess `code-only` for an APK whose manifest changed.

## Preconditions checked before anything is touched

- The candidate's signing certificate must equal the installed APK's (APK Signature Scheme v2/v3). SystemUI shares
  `android.uid.systemui`; a different certificate means no SystemUI after the next boot. A mismatch answers
  `SHELL_CERT_MISMATCH`. An APK without a v2/v3 block is staged with `cert: "unverified"`.
- `path` is an absolute file on the phone.

## Errors

| Code | Meaning |
| --- | --- |
| `LIVE_FAMILY_UNAVAILABLE` | this family is not installed. Say so and stop. |
| `SHELL_LANE_UNAVAILABLE` | the guard is not installed on this phone (PR A4's image step) |
| `SHELL_ARGS_INVALID:<field>` | bad `unit`, `path`, `sha256`, `class`, `to` or `id` |
| `SHELL_STAGE_MISSING:<path>` | no such file |
| `SHELL_CERT_MISMATCH:<a>!=<b>` | candidate signed with another certificate |
| `SHELL_<guard code>[:detail]` | the guard refused: `SHELL_NO_GOLDEN`, `SHELL_NO_STAGE`, `SHELL_QUARANTINED`, `SHELL_ALREADY_ACTIVE`, `SHELL_LOCKED` (another cut is running), `SHELL_TARGET_MOVED`, `SHELL_STAGE_SHA_MISMATCH`, `SHELL_GOLDEN_CORRUPT`, … |
| `SHELL_GUARD_TIMEOUT` | the broker stopped waiting; the guard finishes the trial by itself. Check `shell/status`. |

Inside an evolve commit the same failures arrive as `EVOLVE_SHELL_<code>:<unit>`, a guard rollback as
`EVOLVE_SHELL_ROLLED_BACK:<unit>` (outcome `reverted`).
