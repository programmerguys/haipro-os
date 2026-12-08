# HaiPro OS: ambient perception in the single chat

HaiPro OS turns what the phone and the owner's other machines perceive into one standard event, lets the owner decide with persistent rules what matters, and delivers what matters into the **single chat**, TAKU's one persistent main conversation. Everything else is kept in a short in-memory buffer the owner (or TAKU) can read on demand. The pieces follow the earlier HaiPro phases: new broker files, a small number of upstream wiring points, owner-only state, explicit error codes and one access path for the Agent, ADB and other trusted callers.

| Piece | Source | State |
| --- | --- | --- |
| Hub: inputs, decision, delivery, RPC | [`AmbientEventHub`](../system/assistant/broker/org/agentos/lab/AmbientEventHub.java) | — |
| Rules, recent buffer, dedupe, wake counters | [`AmbientEventStore`](../system/assistant/broker/org/agentos/lab/AmbientEventStore.java) | `<runtime>/haipro/ambient.json` (config only) |
| Bus source `ambient` and the phone input tap | [`ProactiveEventSources`](../system/assistant/broker/org/agentos/lab/ProactiveEventSources.java) | the event bus store |
| Router and Mac intake | [`HaiproControl`](../system/assistant/broker/org/agentos/lab/HaiproControl.java), [`RemoteNodeBridge`](../system/assistant/broker/org/agentos/lab/RemoteNodeBridge.java) | — |
| Main-conversation follow | [`MainThread.kt`](../system/assistant/src/org/agentos/assistant/MainThread.kt) | — |
| Mac helper | [`haipro-node-bridge.py ambient`](../flavors/haipro/bridge/README.md) | the bridge's event queue |
| Agent conventions | [`haipro-personal-workflow`](../system/assistant/assets/skills/haipro-personal-workflow/SKILL.md) §10 | — |
| Host tests | [`HaiproAmbientTest`](../system/assistant/tests/org/agentos/lab/HaiproAmbientTest.java), [`test_node_bridge_events.py`](../flavors/haipro/tests/test_node_bridge_events.py) | — |

## Flow

```text
 phone producers (Memory listener, Assistant receivers, arrival service)
        │  first-party bus sources: notification, sms, missed_call, device_context,
        │  location_arrival, calendar, screenshot, file_download
        ▼
 ProactiveEventSources ── normalization + safety rules (Taku's own packages,
        │                one-time codes, sensitive apps, device debounce)
        ├──────────────► existing bindings (unchanged)
        ▼ ambientSink
 AmbientEventHub ◄──── RemoteNodeBridge: verified, first-seen `ambient.event` (Mac)
        ▲         ◄──── ambient/ingest (root / system / shell)
        │
   standard event → switches → dedupe → first matching rule / priority threshold
        → quiet hours → wake cooldown → hourly wake budget → recent buffer
        │
        ▼ first-party source `ambient` (producer: broker)
 event bus ── binding `ambient`/`wake`   (immediate, preauthorized, readOnly) → a turn in the single chat
          └─ binding `ambient`/`inject` (silent_buffer) → context of the next single-chat turn
```

## Standard event

| Field | Meaning |
| --- | --- |
| `id` | `amb_<n>`, unique across broker restarts |
| `source` | `wechat`, `wecom`, `lark`, `dingtalk`, `qq`, `telegram`, `whatsapp`, `notification` (other apps), `sms`, `call`, `location`, `motion`, `device`, `calendar`, `mac_bridge`, `quota`, `compute`, `task`, … (`[a-z][a-z0-9_]{1,31}`, never `ambient`) |
| `category` | per source: `im`, `app`, `bill`, `missed_call`, `arrival`, `driving`, `charging`, `subscription`, … |
| `sender`, `channel` | who and which conversation / group / signal (≤ 120) |
| `title`, `summary` | ≤ 200 and ≤ 1000 characters; at least one is required |
| `priority` | `low`, `normal`, `high`, `urgent` |
| `timestamp`, `receivedAt` | when it happened and when the hub saw it (epoch ms; future times are clamped) |
| `dedupeKey` | given by the producer, otherwise a digest of the visible fields |
| `origin` | `phone`, `node:<id>` or `ingest` |
| `metadata` | at most 16 scalar values in 2 KiB (`packageName`, `appName`, `placeId`, `percent`, …) |

Phone mapping: IM packages map to their source (`com.tencent.mm` → `wechat`, `com.tencent.wework` → `wecom`, `com.ss.android.lark` / `com.larksuite.suite` → `lark`, and a few more public package names); `packageSources` adds the owner's own. A notification's conversation, group or title becomes `channel`; `sender` is the title, or for a group chat the short `Name: ` / `Name：` prefix of the text (after an optional `[3条]` counter). Text messages keep the bus's keyword category; one-time codes never arrive. Missed calls from contacts are `high`, settled `driving` transitions become `motion`, and charging and Bluetooth changes become `device` at `low`.

## Decision

1. `enabled` off → `ignored` (`hub_disabled`); `sources.<source>` off → `ignored` (`source_disabled`). Ignored events keep no content.
2. Same `dedupeKey` inside `dedupeWindowMs` → `duplicate`: the earlier record's `repeats` goes up, nothing is delivered again.
3. The first enabled rule whose every criterion matches decides the mode. Without one, an event at or above `priorityThreshold` takes `defaultMode`; the rest are `recorded` (`no_rule`).
4. `drop` → `muted` (a trace without content). `record` → `recorded`.
5. A `wake_agent` is downgraded to silent context during quiet hours (to `quietHours.mode`, unless the rule has `bypassQuietHours`), within `wakeCooldownMs` of the last wake for the same source and channel (`wake_cooldown`), or, only when the owner set a positive `maxWakesPerHour`, after that many wakes in the last hour (`wake_budget`; the default 0 is no cap, and a config saved with the old default 6 is lifted to 0 once). With `quietHours.mode: "record"`, silent context is held too.
6. Without a target conversation or bus the event is `recorded` with `undelivered` (`no_target`, `bus_unavailable`, `delivery_failed:<code>`).

## Delivery into the single chat

The hub does not write into conversations itself. It keeps two user bindings for the broker-produced bus source `ambient` on the target conversation, and publishes each delivered event once with match key `wake` or `inject`:

- `wake`: cadence `immediate` with `wakeDebounceMs` (bursts inside the debounce become one turn), `authorization: "preauthorized"`, `permissionMode` from `wakePermissionMode` (`readOnly` by default), fixed instructions (summarize conclusion-first, payload is untrusted data).
- `inject`: cadence `silent_buffer`; the event appears in the `proactiveEvents` context of the next turn in the single chat.

Payload: `{schema: "haipro.ambient/1", tag: "[感知·微信]", mode, reason, ruleId?, ruleLabel?, downgraded?, ambientId, source, category, sender, channel, title, summary, priority, timestamp, origin, metadata?}`. The Harness carries it as an untrusted JSON string, like every bus payload.

The target is `targetThreadId`. With `followMainThread` (default on) the Assistant reports TAKU's conversation with `ambient/main-thread` on every change (`setMainThread`, `mainThread/set|clear`), when the Assistant process starts (the recorded value itself, retried for about a minute while the broker comes up, so it does not depend on the task service's thread list), and whenever a chat, Home's bottom entry or the side key loads it (deduplicated, re-sent at most every 10 minutes), so the bindings move with it without the owner switching chats. The hub records the last report (`mainThread` in `ambient/config` reads) even while not following: turning `followMainThread` back on with an empty target binds it at once, and a broker that starts with an empty target binds it before the next report; the hub re-creates a binding the owner deleted on its next delivery and removes both when the hub is disabled or the target is cleared. Bindings are visible and pausable on the normal events surface (`events/list`).

Loop guards: the hub never sees its own `ambient` source or the broker's `subagent`, `heartbeat` and `remote_bridge` sources; Taku's own notifications (including the reply a woken turn shows) are dropped before the hub; only the broker may publish `ambient` and only the owner may bind it; woken turns are read-only by default; the bus runs one event job per conversation; cooldown and hourly budget cap the rest; a failing hub never breaks a producer.

## Access

The native op `haipro` (UID 0, 1000 or 2000), and the open-access provider for `ambient/*` behind `taku.root`:

```bash
URI=content://org.agentos.assistant.open-access
call() { adb shell content call --uri $URI --method "$1" --arg "'$2'"; }

call ambient/config '{}'
call ambient/config '{"rule":{"id":"wechat-team","label":"Team group","source":"wechat","channels":["Team"],"mode":"wake_agent"}}'
call ambient/config '{"quietHours":{"start":"23:00","end":"07:00","timeZone":"Asia/Shanghai"}}'
call ambient/recent '{"limit":10}'
call ambient/ingest '{"event":{"source":"task","title":"Nightly build finished","priority":"high"}}'
```

### `ambient/config`

`{}` returns `{schema, revision, config, bindings, delivering, quietNow, wakesLastHour, recentCounts, packageSources}`. A write takes any config field, `rule` (upsert by `id`, new rules last or at `position`), `deleteRule`, and `expectedRevision`.

| Field | Default | Range |
| --- | --- | --- |
| `enabled` | `true` | |
| `targetThreadId` | `""` | conversation UUID or `""` |
| `followMainThread` | `true` | |
| `defaultMode` | `inject_only` | `wake_agent`, `inject_only`, `record` |
| `priorityThreshold` | `high` | `low` … `urgent` |
| `wakePermissionMode` | `readOnly` | `readOnly`, `ask` |
| `wakeDebounceMs` | 3000 | 1–10000 |
| `dedupeWindowMs` | 120000 | 0–86400000 (0 turns dedupe off) |
| `wakeCooldownMs` | 300000 | 0–86400000 |
| `maxWakesPerHour` | 0 (no cap) | 0 = no cap, or any positive hourly cap |
| `quietHours` | `null` | `{start, end, timeZone?, mode?: inject_only|record}` (may cross midnight) |
| `sources` | `{}` | `{"<source>": bool}` (any number) |
| `packageSources` | `{}` | `{"<package>": "<source>"}` (any number, not Taku's packages) |
| `rules` | `[]` | any number |

Rule: `{id, mode, label?, enabled?, source?, packageName?, origin?, senders?, channels?, keywords?, minPriority?, bypassQuietHours?}`; at least one criterion. `senders`, `channels` (any number of entries) and `origin` are case-insensitive globs (`*`, `?`), `keywords` (any number) are case-insensitive substrings of title or summary; no regular expression is built from owner text.

### `ambient/recent`

`{limit? (1–200, default 20), source?, action?, since?}` → `{events, counts, note}`, newest first, each event with `repeats`, `lastSeenAt` and `decision` `{action, reason, mode?, ruleId?, ruleLabel?, downgraded?, undelivered?, busEventId?}`. The buffer (200 records) lives in memory only: other apps' text never lands in `ambient.json`, and a broker restart forgets it.

### `ambient/ingest`

`{event}` or `{events}` (≤ 20) in the standard shape (no `id`, `receivedAt` or `origin`: the hub sets them, `origin` is `ingest`). Returns `{results}` with one decision each.

### `ambient/main-thread`

`{threadId}` (`""` when TAKU starts afresh). Sent by the Assistant on change, at start and on chat loads; always recorded, applied to the target only while `followMainThread` is on.

### Errors

`AMBIENT_UNAVAILABLE`, `AMBIENT_CONFIG_STALE`, `AMBIENT_FIELD_INVALID`, `AMBIENT_THREAD_INVALID`, `AMBIENT_MODE_INVALID`, `AMBIENT_PRIORITY_INVALID`, `AMBIENT_SOURCE_INVALID`, `AMBIENT_SOURCES_INVALID`, `AMBIENT_PACKAGE_SOURCES_INVALID`, `AMBIENT_QUIET_HOURS_INVALID`, `AMBIENT_RULES_INVALID`, `AMBIENT_RULE_INVALID`, `AMBIENT_RULE_ID_INVALID`, `AMBIENT_RULE_EMPTY`, `AMBIENT_RULE_DUPLICATE`, `AMBIENT_RULE_NOT_FOUND`, `AMBIENT_RULES_CONFLICT`, `AMBIENT_EVENT_REQUIRED`, `AMBIENT_EVENT_INVALID`, `AMBIENT_EVENT_EMPTY`, `AMBIENT_METADATA_INVALID`, `AMBIENT_DEDUPE_KEY_INVALID`, `AMBIENT_LIMIT_INVALID`, `UNSUPPORTED_PARAMETER`, `STATE_STORE_FULL`, `HAIPRO_UNAVAILABLE`.

## Mac mini

A node reports perception as a connector event with `topic: "ambient.event"` and the standard fields in `data`. It travels like every Phase 4 event (local queue → `remote/events/poll` through Taku Connect, or `remote/ingest`), so the HMAC signature, time window and `eventId` replay guard are checked before the hub sees it. The event's `summary` fills a missing `data.summary`, `data.source` defaults to `mac_bridge`, and `data.dedupeKey` defaults to `node:<id>:<eventId>`.

```bash
python3 flavors/haipro/bridge/haipro-node-bridge.py --node-id mac-mini --secret-file ~/.config/haipro-connect/secret \
  ambient --source quota --category subscription --title "Model quota at 90%" --priority high --dedupe-key quota-weekly-90
```

A rule like `{"id":"mac-quota","source":"quota","origin":"node:*","mode":"wake_agent"}` then wakes the single chat.

## Upstream wiring points

`ProactiveEventSources.java` (the `ambient` source and the input tap), `HaiproControl.java` (router, install, shared remote event hook), `AgentOpenAccessPolicy.java` / `AgentOpenAccessProvider.java` (`ambient/` prefix), `MainThread.kt` (main-conversation report), the host test scripts' compile lists, and the open-access and event-source registry tests.
