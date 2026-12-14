# Installed system-code consumer regression

Run on a **dedicated disposable AVD** with hardware GPU and the candidate TakuAgent installed. Use Android user 0, SELinux Enforcing and an idle guest. Keep other writers, including broker sync and other tests, out of this clone. The script requires an explicit emulator serial, exact AVD name and disposal acknowledgement. It checks the emulator console, guest properties, shell identity, provider target and process. Never point it at a user session. It does not install an APK, change adbd privileges, adjust connectivity, inspect networking, or reset an app or slot manager.

From the repository root, supply the actual serial and AVD name of the running clone. The report path must be new. Each invocation runs one scenario.

```sh
check=system/agent-app/modules/taku-agent/tests/systemcode/verify.py
reports=$(mktemp -d)
python3 -B "$check" notifications --serial "$EMULATOR_SERIAL" --avd-name "$AVD_NAME" --disposable --output "$reports/notifications.json"
```

The notification case requires ordinary shell UID 2000. It records the original notification listener grant, requests access for the Taku listener if needed, and posts uniquely tagged local QA notices. It compares a trial-only probe, a signed activation and a second activation against the order read by the service. An additional notification triggers the second version's intentional exception. The checks cover stale revision, invalid output, automatic rollback, quarantined replay, permission loss, reconnection and undo. The case waits out the ten-second crash-fuse window before the drill. Each run uses a different source digest. The signed history and quarantined revisions stay on the clone. The script restores the original grant even on failure and attempts to cancel only its own tags. On images without tag cancellation, any tags still listed are recorded in `remainingTestTags`.

For the data case use a disposable emulator whose adbd is **already** running as UID 0. First let the real app populate a persistent topic in `files/live_data/local.json`. The default is `feed.cards`. Select another existing persistent topic with `--topic` if necessary. An existing `bus.json`, symlink, active program or mismatched package UID aborts the run.

```sh
python3 -B "$check" data --serial "$EMULATOR_SERIAL" --avd-name "$AVD_NAME" --disposable --output "$reports/data.json"
```

This case delivers a synthetic broker document to the app's file observer, using the existing app value so the display need not change. The document is sent over stdin. The value is excluded from arguments, reports and logs. It checks the real app/broker conflict metadata, default writer, selected writer, a second epoch, TTL expiry and undo. The writer label deliberately says `app` in the broker file. The check reads which backing entry the service actually selected. It does not test a live broker transport. Before removal it sends an empty broker map and verifies the new epoch. Only files matching this run's exact fixture hashes are removed. The original app file is read only and checked by digest.

Both scenarios require an inactive target at entry. Undo restores built-in behaviour, which can have a signed revision distinct from `builtin`. On errors the script only attempts reset when the installed source belongs to this run. If the process dies or another writer intervenes, inspect the failure report and discard the isolated clone. Do not delete the live-data directory, old programs or quarantine records to force a pass. These are emulator functional checks. They provide no physical-device, latency, or boot-continuity evidence.

The following checks run entirely on the host. They exercise target rejection, permission restoration and the staging shell fragments in a temporary directory with Android metadata commands substituted.

```sh
python3 -B -O -m unittest discover -s system/agent-app/modules/taku-agent/tests/systemcode -v
```

## Linked notification and data decisions

Run on a fresh disposable userdebug emulator with UID 0 adbd, an enforcing SELinux policy and
`su 2000 /system/bin/id -u` returning 2000. Prepare the app's persistent local topic as above.
No unrelated app, existing program or notification writer should be present. Only notification
commands run as shell. The test restores the original listener grant, attempts to remove its
temporary tags, and verifies the original local file's digest. Dispose of the clone afterwards.

```sh
python3 -B system/agent-app/modules/taku-agent/tests/systemcode/verify_group.py \
  --serial "$EMULATOR_SERIAL" --avd-name "$EMULATOR_NAME" --disposable --output "$reports/group.json"
```

One function controls both services. Check the two service results in each receipt. A new
notification causes the second revision to return an invalid writer for the data service.
Both owners must recover to the same previous program. The first activation's stale reset
must fail even though its code digest matches the recovered version. Undo with the fresh
activation, then check that the two independent domains are released and readable.

Use a separate report and add `--cold` for the grant and restart scenario. It revokes and restores
the test listener, explicitly force-stops TakuAgent, opens Home, and requires a new PID, the same
signed content and a fresh activation. Verify that a stale reset fails, a fresh undo releases
both services, and the complete original local data file is byte-identical. This scenario tests
persistence. Never include it in a hot update timing or work-continuity claim. A truly changed
Feed during the test invalidates the file comparison. Keep the failed report and inspect the
writer instead of changing the comparison to ignore timestamps.
