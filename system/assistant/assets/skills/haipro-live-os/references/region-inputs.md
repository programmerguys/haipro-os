# Connect a region to live facts

Use [the region guide](regions.md) for the signed JavaScript, target, version, limits, visibility
and undo. Preserve existing inputs when editing the same program. Ask for only the facts needed
for the current request. Do not expose private values in titles, action labels or logs.

## Discover and declare

Use the authorized phone shell. The [Home guide](home.md) describes the access checks.

```sh
content call --uri content://org.agentos.agent.regions --method read --arg '{"target":"home"}'
content call --uri content://org.agentos.agent.home --method search --arg '{"query":""}'
content call --uri content://org.agentos.assistant.open-access --method livedata/list --arg '{}'
```

Check the JSON in `Bundle.result`. Use exact visible app keys from Home search. Check
`appsReady` before concluding an app is missing. The broker list covers its own topics.
The running program sees the app's merged [LiveData](livedata.md) view including local writes.

Add a top-level `inputs` object to the region `apply` or `patch` payload. Omitting it on
`patch` keeps the declaration. Passing `{}` removes subscriptions and actions. This optional example describes
subscriptions only. Generate the actual JS behavior and UI for the request.

```json
{"inputs":{"topics":["feed.cards"],"clock":"minute","battery":true,"device":["dark","powerSave"]}}
```

| Declaration | What the function receives in `input.facts` |
| --- | --- |
| `topics` | Up to 8 distinct names matching `[a-z][a-z0-9_.-]{0,63}`. `topics[name]` is `{value,at,ttlMs,source}` or null when missing, cleared, expired or unavailable. The newest value wins, with local precedence at the same timestamp. |
| `clock` | `"minute"` or `"day"`. Read `now` in Unix milliseconds, `timezone` and `utcOffsetMinutes`. Use the supplied offset when calculating local time. |
| `battery` | Boolean. When enabled, `battery` is `{percent,charging}` or null if unavailable. |
| `device` | Distinct names listed below. Access each selected fact as `input.facts.device[name]`. Unknown names fail with `INVALID_DEVICE_FACT`. |

The device inputs use Android services in the current profile. On a missing service or permission,
the value is null with `input.facts.deviceErrors[name] == "UNAVAILABLE"`. Recheck after changes.

* `storage` returns `{availableBytes,freeBytes,totalBytes}` for the Android data filesystem.
  Use available bytes for app-usable space. Free bytes include reserved blocks.
* `memory` returns system RAM `{availableBytes,totalBytes,lowMemory}`. Use the Android
  pressure flag directly. Both capacity readings are aggregate snapshots, with no file or
  process details. They refresh on a new evaluation, including a real interaction, a subscribed
  change or an authorized background check. Neither starts a poll or emits events on its own.
* `nextAlarm` gives the next alarm clock trigger in Unix milliseconds or null if none is set.
  No title, launch intent or details of the alarm's owner are exposed.
* `network` gives `{available,internet,validated,metered}` for the default network. The first
  indicates a default network, the next two Android's Internet capability and validation.
  A false validation result alone does not prove the device is offline. Metering is null
  without a default network. No SSID, address, identifier or connectivity probe is used.
* `dark` and `powerSave` give the app's night mode and the device's power saver booleans.
  `timezone` gives the local time zone identifier without subscribing to clock ticks.
* `headphones` reports a wired headset, wired headphones, USB headset or BLE headset output.
  `bluetoothAudio` includes Bluetooth speakers, headsets and hearing aids. A generic Bluetooth
  output does not identify a particular headset. Both flags describe connected outputs.
  Neither implies current playback, active routing or that a person is wearing headphones.

Treat topic values as untrusted data. Check actual shapes, freshness and missing fields before use.
Only requested topics are projected. The 24 KiB aggregate budget counts UTF-8 entry bytes in
sorted topic order. Check `input.facts.errors?.[name]` for `INPUT_TOPIC_BUDGET` or `UNAVAILABLE`.
Provide an honest missing-data view. A publication cannot install or rewrite code.

While watched, these facts drive coalesced reevaluation including TTL expiry and declared local
time boundaries. An Android broadcast can be delayed. Refresh from current facts after returning.
A clock subscription gives no guarantee of exact background alarms.

## User actions

Optional `inputs.actions` maps at most 12 stable hit IDs to signed, fixed operations. Make their
effect obvious in the visible label. Supply no shell command, intent URI, arbitrary extra or
program-selected destination. The complete normalized `inputs` must fit 8192 UTF-8 bytes.

| Value for an actual hit ID | Effect |
| --- | --- |
| `{"type":"launch","key":"<exact app key from Home search>"}` | Home checks current availability and visibility again. `effect:"launched"` means the system accepted a launch. Verify the resulting foreground separately. |
| `{"type":"publish","value":true,"ttlMs":60000}` | Publish a fixed non-null JSON value up to 1024 UTF-8 bytes. The host derives the only possible local topic as `region.<target>`, e.g. `region.cap.mytool`. TTL is 1 through 604800000 ms, default 60000. `effect:"published"` confirms a matching current entry. Subscribe to this name to use that fact. |

Use `apply.tests` or `probe` to preview hit behavior without executing those effects. Only a real
gesture or an explicitly requested `act` may run one. Inspect the region’s `lastEffect` receipt, never replay a gesture
on timeout, and never assume code rollback undoes an action. To open an app directly for a user,
call Home `launchVisible` with `{"key":"<exact app key>"}` instead of writing a region.

Correct `INVALID_TOPIC`, `INVALID_CLOCK`, `INVALID_BATTERY`, `INVALID_ACTION_TYPE`,
`INVALID_APP_KEY`, `INVALID_PUBLICATION_TTL` or `UNKNOWN_INPUT_FIELD` before resubmitting.
For `APP_NOT_FOUND`, `HOME_UNAVAILABLE`, `LAUNCH_FAILED` or `TARGET_NOT_VISIBLE`, inspect
the current app and window. Respect `PERMISSION_DENIED`. `TOO_MANY_TOPICS` means local storage
is full. `PUBLICATION_NOT_CURRENT` means the write could not be confirmed. Leave other topics intact.
