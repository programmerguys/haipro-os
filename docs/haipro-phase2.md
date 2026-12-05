# HaiPro OS Phase 2: work-item board, heartbeat and remote nodes

HaiPro OS is a fork of Taku OS. Phase 2 adds three broker features. Each one follows the existing proactive event bus design: commit to a copy and persist it before publishing, keep owner-only state files, return explicit error codes, and route every outcome through the bus.

| Piece | Source | State |
| --- | --- | --- |
| Work-item board | [`WorkItemStore`](../system/assistant/broker/org/agentos/lab/WorkItemStore.java) | `<runtime>/haipro/workitems.json` |
| Heartbeat evaluator | [`HeartbeatEvaluator`](../system/assistant/broker/org/agentos/lab/HeartbeatEvaluator.java) | `heartbeat` section of the same file |
| Remote-node bridge | [`RemoteNodeBridge`](../system/assistant/broker/org/agentos/lab/RemoteNodeBridge.java) | `<runtime>/haipro/remote.json`, config `remote-nodes.json` |
| RPC router and timer | [`HaiproControl`](../system/assistant/broker/org/agentos/lab/HaiproControl.java) | — |
| Reference node service | [`flavors/haipro/bridge/`](../flavors/haipro/bridge/README.md) | runs on your own Mac or Linux machine |

`<runtime>` is `/data/local/agentos/runtime`. All files are written atomically (temporary file, fsync, rename) with mode `0600` in a `0700` directory. If a file can't be read, it's kept as `*.invalid-<ms>.json` and the feature starts empty, so the broker keeps running.

## Access

The calls below go through one native op, `haipro`. NativeBridge accepts it only from UID 0, 1000 or 2000 (root, system or shell, which covers the Agent and ADB). The open-access provider maps `workitems/*`, `heartbeat/*` and `remote/*` to that op and requires the `taku.root` scope for them (`AgentOpenAccessPolicy`). An ordinary third-party app gets `PERMISSION_DENIED` unless the user granted it root scope in the App Permission Center.

```bash
URI=content://org.agentos.assistant.open-access
call() { adb shell content call --uri $URI --method "$1" --arg "'$2'"; }
```

## Work items

Each item has the fields `id` (`wi_<n>`), `title` (≤200), `status` (`active`, `waiting_user`, `blocked`, `done`), `nextStep` (≤1000), `delegateRef` (the open delegated task, for example `remote:mac-mini/rt_…` or `subagent:<taskId>`), `priority` (−100…100, default 0), `stallCount`, `lastProgressAt`, `lastNudgedAt`, `createdAt`, `updatedAt` and `notes` (the last 50 `{at, text}`).

| Call | Arguments | Result / errors |
| --- | --- | --- |
| `workitems/list` | `status`? | `items` (open first, then priority, then longest without progress), `counts` |
| `workitems/get` | `id` | `item`; `WORKITEM_NOT_FOUND`, `WORKITEM_ID_INVALID` |
| `workitems/add` | `title`, `nextStep`?, `status`? (not `done`), `priority`?, `delegateRef`?, `notes`?/`note`? | `item`; `WORKITEM_TITLE_REQUIRED`, `WORKITEM_CAPACITY` (200 open) |
| `workitems/update` | `id`, `title`?, `nextStep`?, `status`? (not `done`: `WORKITEM_USE_DONE`), `delegateRef`? (`""`/`null` clears), `priority`?, `note`?, `progress`?, `expectedUpdatedAt`? (`WORKITEM_STALE`) | `item` |
| `workitems/done` | `id`, `note`? | `item` (idempotent: `alreadyDone`); also closes the delegate |

Progress means something actually moved the item: a new `nextStep`, a note, a status change, a delegate being attached or closed, or `progress:true`. Progress resets `stallCount` and sets `lastProgressAt`. A change to only the title or priority doesn't count as progress.

## Heartbeat

Each round works through these rules in order:

1. If any open item has a `delegateRef`, or any item is `waiting_user`, the round is **skipped silently** (`reason` `delegate_open` / `waiting_user`). Someone is already being waited on, so the heartbeat doesn't push again.
2. If not, the highest-priority `active` item is picked (on a tie, the one that has gone longest without progress), and an `advance` trigger is produced for it.
3. When the item picked was already nudged and nothing moved it since, `stallCount` goes up by one. Once `stallCount` reaches `stallLimit` (default 3), the item becomes `blocked`, a note is recorded, and the round produces a `blocked` attention event (`needsUser: true`) in place of another nudge.

`advance` and `blocked` rounds are published on the first-party `heartbeat` source (`matchKey` = kind). The bus then handles delivery, do-not-disturb, deduplication (`hb:<round>:<itemId>`) and proposal confirmation as usual. Only the user surface can bind `heartbeat`, so an agent can't grant itself autonomy.

| Call | Arguments | Result |
| --- | --- | --- |
| `heartbeat/status` | — | `enabled`, `cron`, `stallLimit`, `round`, `lastResult`, `counts`, `preview` (what the next round would do, uncommitted) |
| `heartbeat/evaluate` | `dryRun`? | one round now: `action` (`skip`, `idle`, `advance`, `blocked`), `reason`, `item`, `payload`, `event` (bus result) |
| `heartbeat/configure` | `enabled`?, `cron`? (`{"expr":"*/30 9-21 * * *","timeZone":"Asia/Shanghai"}` or `null`), `stallLimit`? (1–20) | the configuration; `HEARTBEAT_CRON_REQUIRED`, `EVENT_CRON_INVALID` |

The cron schedule uses `ProactiveCron`, the same parser as cron bindings. A broker timer checks it every 15 seconds. When the device was off and slots were missed, one round runs on wake, not one per missed slot.

```bash
call workitems/add '{"title":"Renew passport","nextStep":"Book an appointment","priority":5}'
call heartbeat/configure '{"enabled":true,"cron":{"expr":"0 9-21/2 * * *","timeZone":"Asia/Shanghai"}}'
call events/set '{"threadId":"<conversation>","source":"heartbeat","matchKey":"*","label":"HaiPro heartbeat"}'
call heartbeat/evaluate '{"dryRun":true}'
```

## Remote nodes

The config lives at `<runtime>/haipro/remote-nodes.json`, which must be `0600` and is written by root. Any other mode is refused with `REMOTE_CONFIG_PERMISSIONS`.

```json
{"schema":"haipro.remote-nodes/1","trustedHosts":[],
 "nodes":[{"id":"mac-mini","label":"Mac mini","url":"https://bridge.example.org","tasks":["echo","notes.search"],
           "secretFile":"/data/local/agentos/runtime/haipro/secrets/mac-mini.key"}]}
```

- `url` must use `https://`. `http://` is allowed only for a host listed in `trustedHosts`. A URL with credentials, a query or a fragment is rejected (`REMOTE_URL_INVALID`, `REMOTE_URL_UNTRUSTED`, `REMOTE_URL_SCHEME`).
- The secret comes from `secretFile` (an owner-only file, else `REMOTE_SECRET_PERMISSIONS`) or from `secretEnv` (an environment variable of the broker process). It must be at least 32 characters. An inline `secret`/`key`/`token` is refused with `REMOTE_SECRET_INLINE_FORBIDDEN`. No call ever returns a secret.
- Every request in both directions is signed with HMAC-SHA256 over `"v1\n" + timestamp + "\n" + METHOD + "\n" + path + "\n" + sha256hex(body)`. The signature goes in `X-HaiPro-Signature: v1=<hex>` and the Unix-seconds timestamp in `X-HaiPro-Timestamp`. Timestamps more than ±300 s off are refused (`REMOTE_TIMESTAMP_SKEW`). Each accepted `eventId` is remembered for longer than that window, so a replayed request comes back as `duplicate`.

| Call | Arguments | Result / errors |
| --- | --- | --- |
| `remote/nodes` | `validate`? (a candidate node entry) | `nodes` (with `secretReady`, never the secret), `errors`, `trustedHosts`; or `{valid, node|error}` |
| `remote/tasks` | `nodeId`?, `limit`? | dispatched tasks, newest first |
| `remote/dispatch` | `nodeId`, `task` (must be in the node's `tasks`), `input`? (object ≤ 8 KiB), `workItemId`? | `taskId` (`rt_<24 hex>`), `state: dispatched`, `delegateRef`; `REMOTE_TASK_NOT_ALLOWED`, `REMOTE_DISPATCH_REJECTED:<status>`, `REMOTE_NODE_UNREACHABLE` |
| `remote/ingest` | `nodeId`, `timestamp`, `signature`, `body` (the exact signed text) | `accepted`, `event` (bus result), `task`, `closedWorkItems`; or `duplicate`; `REMOTE_SIGNATURE_INVALID`, `REMOTE_TASK_UNKNOWN`, `REMOTE_NODE_MISMATCH`, `REMOTE_KIND_INVALID` |

A dispatch is sent to `<url>/v1/tasks/dispatch` with redirects disabled and a 10 s timeout. With `workItemId`, it becomes that item's `delegateRef`, which keeps the heartbeat quiet until a terminal receipt (`completed`, `failed`, `rejected`, `cancelled`) arrives. At that point the delegate is cleared and the outcome is written as a note. Receipts and connector events (`kind: "event"`, `topic`) are published on the first-party `remote_bridge` source (`matchKey` = node ID). Only the user can bind that source. If publishing fails, nothing is committed and the node may retry.

## Tests

- `bash system/assistant/test-haipro-host.sh` runs `HaiproWorkItemsTest` (persistence and restart, state transitions, silent rounds, priority pick, the three-round stall to `blocked`, cron ticks, the RPC surface on the real event bus) and `HaiproRemoteBridgeTest` (URL trust, secret sources, a cross-language HMAC vector, the time window, tampering, replay across a restart, signed dispatch, receipts closing delegates, connector events).
- `python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'` covers the reference node service, including the same HMAC vector and an HTTP end-to-end test.
