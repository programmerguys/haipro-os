# Shell warm-cut lane (SystemUI / Launcher3)

<!-- SPDX-License-Identifier: Apache-2.0 -->

PR A4. Swaps the SystemUI or Launcher3 APK on the phone's writable `/system_ext` layer and restarts **that one
process**, with an on-device guard that rolls back on its own: prev → golden → `stop && start` on golden. It is a
"seconds" lane, not a sub-second one (spec §2.9); sub-second shell behaviour comes from policy tables (C1).

The lane accepts an APK from anywhere. Building one from source needs a pinned source tree on a builder (spec Q1);
this Mac has none, so `haipro ship --hot` keeps blocking SystemUI / Launcher3 changes with exit code 3 until
`$HAIPRO_SHELL_BUILDER` points at one.

## Files

| Path | What |
| --- | --- |
| `flavors/haipro/liveos/shell/units.json` | the unit registry (`haipro.shell-units/1`); the hot router reads its `sources` |
| `flavors/haipro/liveos/shell/guard.sh` | the device guard → `/system_ext/bin/haipro-shell-guard` (POSIX sh + toybox) |
| `flavors/haipro/liveos/shell/haipro-shell-guard.rc` | boot guard → `/system_ext/etc/init/` |
| `flavors/haipro/liveos/shell/apkdiff.py` | `code-only` / `res-drift` / `manifest` classifier; APK signer certificates |
| `flavors/haipro/liveos/shell/build_tree.py` | the `tree` build backend (docker or ssh builder) and `prebuilt` |
| `flavors/haipro/liveos/cli/shell.py` | `scripts/haipro live shell …` |
| `flavors/haipro/tests/test_liveos_shell_{guard,cli,apkdiff}.py` | host tests (guard on a simulated phone) |

`guard.sh`, the rc and each unit's golden copy belong to the self-healing kernel (spec §0.5): no hot lane addresses
them. `golden` and `cut` install or refresh the guard when its sha256 differs from the checkout.

## Units

| Unit | Package / process | Soong module | Restart | Probe (3 s) |
| --- | --- | --- | --- | --- |
| `systemui` | `com.android.systemui` | `SystemUI` | `kill <pid>` (persistent, AMS restarts it) | `cmd statusbar island state` prints JSON |
| `launcher` | `com.android.launcher3` | `Launcher3QuickStep` | `am force-stop` | `dumpsys activity service …TouchInteractionService` contains `SERVICE com.android.launcher3/com.android.quickstep.TouchInteractionService` |

The device path is never written down: `pm path <package>` resolves it at `golden` time and `cut` refuses with
`TARGET_MOVED` if it changed. The Launcher3 package and module names follow AOSP and are verified by the device round
(spec V6). The launcher probe looks for the `SERVICE <component>` line rather than the bare class name, because
`dumpsys` echoes the requested name when nothing matches.

The guard carries its own copy of the table (it cannot read JSON); `test_unit_table_matches_units_json` keeps them
equal.

## A cut, step by step

```
host: apkdiff (vs golden) → cert check → adb push → guard stage → guard cut --detach → poll status --id
device (guard, root, detached with setsid, ignores HUP/INT/PIPE):
  1 pending.json written + synced              (armed)
  2 APK in service → <dir>/.haipro-prev (hard link; prev/ copy without links), oat/ → .oat.prev   (prev-saved)
  3 candidate → <dir>/.<apk>.next, owner/mode/label of the target, sync
  4 mv -f in the same directory                (swapped)        then: res-drift → overlay disable/enable
  5 kill <pid> | am force-stop | stop && start (restarted)      (manifest class → stop && start)
  6 every 100 ms: no new pid in 5 s → no-start; pid changes or vanishes → flap; probe not passed 3 s after
    the new pid → probe; stable to the end of the 10 s commit window → commit
  7 commit: pending.json removed, .oat.prev dropped, `cmd package compile -m speed -f` in the background
    fail:   candidate quarantined → prev → golden → stop && start on golden
```

Every rung of the rollback ladder is watched the same way (no-start / flap / probe), only with a commit window equal
to the probe deadline. When prev and golden are the same bytes and prev just failed, golden is not tried again.

The rungs sit beside the target as hard links (`<dir>/.haipro-prev`, `<dir>/.haipro-golden`), so putting one back is
`ln` + `mv` on the target's own filesystem: no APK bytes move. The Pixel 9 round measured the old path at 16.8–19.7 s
for a SystemUI recovery, almost all of it a 43 MB copy from `/data` onto the system overlay plus its sync. Golden is
linked when it is captured (or copied there once, off the recovery path, when the target no longer holds it); prev is
linked at step 2. The names do not end in `.apk`, because PackageManager parses every `*.apk` in a package directory
as a split. Each rung is used only when its sha256 matches; otherwise the guard falls back to `golden/<apk>` (always
kept) or `prev/<apk>`. On a filesystem without hard links, prev is copied to `prev/` as before and golden once into
the directory. An in-place write to the target (not something the guard does) also changes a link that shares its
inode; the sha check catches that, and `golden` repairs the golden rung.

## Guard reference

```
haipro-shell-guard golden   <unit>
haipro-shell-guard stage    <unit> <apk> <sha256>
haipro-shell-guard cut      <unit> [--detach] [--class code-only|res-drift|manifest] [--id ID] [--pusher WHO]
haipro-shell-guard status   [<unit>] [--id ID]
haipro-shell-guard rollback <unit> [prev|golden]
haipro-shell-guard recover  [<unit>]
haipro-shell-guard boot | boot-ok | version
```

Exit codes: `0` committed / done, `10` rolled back to prev, `11` rolled back to golden, `12` rolled back and the probe
still failed (`stop && start` was run), `20` refused (nothing changed), `1` other error. Every answer is one JSON line.

Refusals (`{"ok":false,"code":…}`, exit 20): `UNKNOWN_UNIT`, `BAD_ARGS`, `LOCKED`, `NO_GOLDEN`, `NO_STAGE`,
`STAGE_MISSING`, `STAGE_SHA_MISMATCH`, `QUARANTINED`, `TARGET_UNRESOLVED`, `TARGET_MISSING`, `TARGET_MOVED`,
`ALREADY_ACTIVE`. Errors (exit 1): `GOLDEN_CORRUPT`, `COPY_FAILED`, `SWAP_FAILED`, `WRITE_FAILED`, `LOCK_STUCK`,
`GUARD_NO_ROOT`.

Result outcomes: `committed`, `rolled_back_prev`, `rolled_back_golden` (exit 11 or 12), `aborted` (a trial found
after a crash that never swapped), `rejected` / `error` (a detached cut that was refused; written to
`results/<id>.json` so the poller learns about it), `noop` (rollback to what is already active).

### On the device

```
/data/haipro/shell/
  .lock/pid                       one mutating guard at a time
  boot-attempts                   boots since the last sys.boot_completed
  evolve-clean-requested          left after 3 unfinished boots, for the broker (B4)
  <unit>/golden/<apk> golden.json captured once, never overwritten (path, sha256, size, owner, mode, label)
  <unit>/prev/<apk>   prev.sha    the APK in service before the last trial (only when hard links are unavailable)
  <unit>/stage/<apk>  <apk>.sha256
  <unit>/pending.json             {unit,id,target,stagedSha,prevSha,class,armedAtMs,deadlineMs,pusher,guardPid,phase}
  <unit>/state.json               {unit,package,active,goldenSha,prevSha,target,linked{prev,golden},quarantine,history,lastResult}
<target dir>/.haipro-golden .haipro-prev   rollback rungs: hard links beside the target (same filesystem)
  <unit>/active quarantine history last.json results/<id>.json guard.log
```

### Boot guard

`on post-fs-data` → `boot`: clears the lock (no guard can run yet), puts any unit that still has `pending.json` back
to prev (or golden) with a file swap only, quarantines the candidate, counts the boot; at 3 counted boots every unit
goes back to golden and `evolve-clean-requested` is left. `on property:sys.boot_completed=1` → `boot-ok` resets the
count. `boot` never waits on a process or a service, so it cannot hold up init.

## Host CLI

```
scripts/haipro live shell units [--json]
scripts/haipro live shell golden   --unit systemui [--serial S] [--pull DIR]
scripts/haipro live shell build    --unit systemui --backend tree|prebuilt [--apk PATH] [--out DIR] [--builder CFG] [--dry-run]
scripts/haipro live shell diff     --unit systemui --apk PATH [--golden PATH]
scripts/haipro live shell cut      --unit systemui --apk PATH [--allow-soft-restart] [--no-cert-check] [--timeout S] [--json]
scripts/haipro live shell status   [--unit systemui] [--json]
scripts/haipro live shell rollback --unit systemui [--to prev|golden]
scripts/haipro live shell drill    --unit systemui --poison no-start|pusher-dies|reboot-mid-trial
```

`cut --json` (`haipro.shell-cut/1`): `{unit, id, sha256, class, pushedMs, swapMs, restartMs, probeMs, recoverMs,
totalMs, outcome, reason, code, exit, pidBefore, pidAfter, goldenSha256, guard, certCheck, warnings, diff}`. The fields of
spec §2.7 are all there; the rest are evidence.

- **Classification.** `manifest` needs `--allow-soft-restart` (`SOFT_RESTART_NOT_ALLOWED`, exit 20). `res-drift`
  rebuilds the idmaps of the enabled overlays that target the package (`cmd overlay list` → disable / enable).
- **Certificates.** The candidate's signer certificate must equal the golden copy's, or the package manager drops the
  package at the next boot (`CERT_MISMATCH`). Read from the v3.1 / v3 / v2 block without the SDK; `apksigner` only
  for v1-only APKs; neither → `CERT_CHECK_UNAVAILABLE` unless `--no-cert-check` (test builds, drills).
- **Polling.** adb failures while polling are retried until `--timeout`; a trial whose guard died (`orphan`) is
  finished with `recover`.
- **Golden cache.** `~/.cache/haipro/live-shell/<serial>/<unit>/<sha256>.apk` (`$HAIPRO_SHELL_CACHE`).

### Build backends

`prebuilt` copies any APK to `OUT/<unit>.apk` with `build.json`. `tree` reads a builder file (`--builder` or
`$HAIPRO_SHELL_BUILDER`, schema `haipro.shell-builder/1`):

```json
{"schema": "haipro.shell-builder/1", "transport": "docker", "image": "…", "volume": "…",
 "platform": "linux/amd64", "lunch": "lineage_tokay-<release>-userdebug", "jobs": 4, "cpus": 4, "memoryGiB": 24}
{"schema": "haipro.shell-builder/1", "transport": "ssh", "host": "builder", "tree": "/srv/lineage",
 "workdir": "/srv/haipro-shell", "lunch": "lineage_tokay-<release>-userdebug", "jobs": 4}
```

The builder runs the unit's `image/apply-<name>-patches.py` for each `image/<name>/` source, `lunch`, then
`nice -n 10 m -j<jobs> <soongModule>`, and copies `out/target/product/*/…app/<module>/<module>.apk` out. The
docker transport mounts the checkout read-only with `--network=none`, like `pixel9-image.py updater-preview`; the ssh
transport rsyncs `image/` and the unit's sources to `workdir/taku`. `--dry-run` prints the commands.

## Test-only knobs

`HAIPRO_SHELL_ROOT`, `HAIPRO_SHELL_TICK`, `HAIPRO_SHELL_START_MS`, `HAIPRO_SHELL_PROBE_MS`,
`HAIPRO_SHELL_COMMIT_MS`, `HAIPRO_SHELL_SOFT_WAIT_MS` move the guard's directory and shorten its deadlines. They are
root-only environment on a device and are not set by any shipped caller.

## Attack surface (spec §5.12, A4), answered in code and tests

| Question | Answer | Test |
| --- | --- | --- |
| Is every step idempotent after `kill -9`? | `pending.json` is armed first; recovery looks at the target's sha256, not the phase: still prev → `aborted` (oat/ put back, nothing restarted); otherwise quarantine + rollback ladder. Every mutating command recovers an orphaned trial before doing anything; `boot` does it with file swaps only. | `test_kill9_*`, `test_8_*`, `test_8b_*`, `test_orphaned_trial_is_finished_by_the_poller` |
| `pidof` empty during the restart gap, or still the old pid | before a new pid is seen, empty and the old pid both mean "not started yet" (5 s deadline); after it, any change or emptiness is a flap | `test_2_*`, `test_3_*`, `test_5_*` |
| `mv` degrading to a copy across filesystems | the temporary file is created in the target's own directory, so the rename cannot cross a filesystem; the target's sha256 is checked after the rename | `test_1_normal_commit` (no `.next` left) |
| A rollback copying a large APK across partitions | rungs are hard links beside the target; a rollback is `ln` + `mv` there, with a copy only when links are unavailable or a rung's sha256 is wrong | `FastRollbackTest` |
| `pending.json` written, swap never happened, then `boot` | target sha equals `prevSha` → `aborted`, oat/ restored, candidate not quarantined | `test_8b_pending_written_but_never_swapped` |
| The probe itself hangs | every probe attempt runs under `timeout -s KILL` with the time left before the probe deadline; `pm` / `am` / `cmd` are bounded too | `test_4_*`, `test_pm_that_hangs_is_cut_off` |
| Two `cut`s at once | `mkdir` lock; a live owner → `LOCKED` (exit 20, also reported to a detached caller through `results/<id>.json`); a dead owner is taken over under a second lock so two takers cannot delete each other's fresh lock | `ConcurrencyTest` |
| Arithmetic on Android's 32-bit mksh | time is milliseconds since the guard started (`/proc/uptime`), never epoch ms; epoch values are only printed | `test_posix_toybox_only` |
| The fallback rung is quarantined | the golden sha and the current prev sha are never quarantined | `test_7_*`, `RollbackTest` |

## Not verified yet (device round, after merge)

Spec §7.1 V1–V6 belong to this lane and are open until the Pixel 9 round: the visible SystemUI gap, `pm install -r`
refusing a persistent app, resources after a process-only restart, RescueParty thresholds, init running the guard in
`u:r:su:s0` at `post-fs-data`, and the Launcher3 names. `sync -f` (syncfs) is assumed in toybox; the guard falls
back to a global `sync`. The status page is [`status/A4.md`](status/A4.md).
