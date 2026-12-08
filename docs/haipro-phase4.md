# HaiPro OS Phase 4: Taku Connect transport, event pull and task templates

HaiPro OS is a fork of Taku OS. Phase 2 let the phone dispatch work to the owner's Mac or Linux machine and accept signed receipts, but only over a URL the phone could reach, and receipts had to be pushed back over `adb` or an outbox. Phase 4 removes both limits:

1. A node can be reached through the owner's **Taku Connect** relay. The Mac's bridge listens only on `127.0.0.1` and needs no port forwarding, VPN or public TLS.
2. The phone **pulls** a node's durable event queue with a persisted cursor. Receipts and connector events (GitHub, mail and chat scripts on the Mac) wait in the queue until the phone collects them, even across restarts.
3. The Mac runs **owner-defined task templates** asynchronously, with a working-directory allowlist, timeout and output cap. Each receipt goes into the queue. When the phone pulls it, the work item's `delegateRef` closes and the bound conversation wakes up through the event bus.

| Piece | Source | State |
| --- | --- | --- |
| Connect client (device key, DPoP, sessions) | [`ConnectRelayTransport`](../system/assistant/broker/org/agentos/lab/ConnectRelayTransport.java) | `<runtime>/haipro/connect/identity.json` |
| Connect nodes, `remote/events/poll`, cursors | [`RemoteNodeBridge`](../system/assistant/broker/org/agentos/lab/RemoteNodeBridge.java) | `cursors` in `<runtime>/haipro/remote.json` |
| RPC router and poll timer | [`HaiproControl`](../system/assistant/broker/org/agentos/lab/HaiproControl.java) | — |
| Mac bridge: queue, emit, templates | [`flavors/haipro/bridge/haipro-node-bridge.py`](../flavors/haipro/bridge/haipro-node-bridge.py) | `~/.haipro-bridge/events.sqlite3` |

`<runtime>` is `/data/local/agentos/runtime`. The Phase 2 rules still hold: owner-only files, atomic writes, explicit error codes, and one access path for the Agent and ADB. Every call uses the `haipro` native op, and the open-access provider gates `remote/*` behind `taku.root`.

## Trust model

The Connect relay carries traffic between the phone and the Mac, but it is not trusted with content:

- **Transport authentication (Connect).** The phone proves possession of its device key on every relayed request with an RFC 9449 DPoP proof bound to a short-lived machine session token. The desktop gate checks the proof, then removes `Authorization` and `DPoP` before it forwards the request to `127.0.0.1`.
- **End-to-end authentication (HaiPro).** The Phase 2 HMAC-SHA256 headers (`X-HaiPro-*`) pass through the relay unchanged and are checked by the bridge. The bridge signs each event, and it also signs the whole poll answer. A relay therefore can't forge a task, drop or reorder events, or move the cursor.

## Phone side

### Connect node configuration

A Connect node in `remote-nodes.json` (root-owned, `0600`) has `"transport": "connect"` and no `url`:

```json
{
  "schema": "haipro.remote-nodes/1",
  "nodes": [
    {
      "id": "mac-mini",
      "label": "Mac mini (Connect)",
      "transport": "connect",
      "controlPlaneUrl": "https://connect.example.com",
      "machineId": "<machine id from the Connect machine list>",
      "target": "haipro",
      "accountTokenFile": "/data/local/agentos/runtime/haipro/secrets/connect-account.token",
      "tasks": ["echo", "system.status", "template.run"],
      "secretFile": "/data/local/agentos/runtime/haipro/secrets/mac-mini.key",
      "pollSeconds": 60
    }
  ]
}
```

| Field | Rule |
| --- | --- |
| `transport` | `direct` (default; needs `url`) or `connect` (`url` refused: `REMOTE_CONNECT_URL_FORBIDDEN`) |
| `controlPlaneUrl` | Your Connect control plane. Always `https://`, even for a host listed in `trustedHosts`. No credentials, query or fragment |
| `machineId` | `[A-Za-z0-9][A-Za-z0-9_-]{0,63}` (`REMOTE_CONNECT_MACHINE_INVALID`) |
| `target` | `[a-z0-9]{1,16}`, default `default`: the Connect target that maps to the bridge's loopback port (`REMOTE_CONNECT_TARGET_INVALID`) |
| `accountTokenFile` | Absolute path to an owner-only file with the account bearer token for the control plane. Read at use time and never returned |
| `clientKeyId` | Optional. Without it, the ID saved by `remote/connect/identity` `register` is used |
| `pollSeconds` | Optional, for both transports: `0` (manual) or 30–3600. The background poll timer pulls the node on this interval |

Any of `secret`, `key`, `token`, `accountToken`, `machineSessionToken`, `bootstrapCode` or `privateKey` in a node entry is refused with `REMOTE_SECRET_INLINE_FORBIDDEN`. Connect-only fields on a direct node are refused with `REMOTE_NODE_FIELD_INVALID`.

The account token belongs to your Connect account. The broker doesn't refresh it: when it expires, bootstraps fail with `CONNECT_BOOTSTRAP_FAILED:401`. Replace the file and nothing else needs to change. An open machine session keeps working until it expires (normally 15 minutes).

### Connect protocol as implemented

| Step | Request | Notes |
| --- | --- | --- |
| Device key | — | EC P-256 (`secp256r1`), created on first use and stored as PKCS#8 in `connect/identity.json` (`0600`, directory `0700`). The broker runs as root outside any app, so AndroidKeyStore isn't available to it. File permissions are the boundary, as for the other HaiPro secrets |
| Register | `POST {controlPlaneUrl}/connect/v1/client-keys`, `Authorization: Bearer <account token>`, `{platform: "taku-os", deviceLabel, publicKeyJwk}` | Saves `clientKey.id` per control plane. A returned `dpopJkt` that doesn't match the local key's RFC 7638 thumbprint is refused (`CONNECT_JKT_MISMATCH`) |
| Bootstrap | `POST {controlPlaneUrl}/connect/v1/machines/{machineId}/session-bootstrap`, `{clientKeyId, target}` | Uses `tunnelOrigin` exactly as returned (https, host only, otherwise `CONNECT_TUNNEL_ORIGIN_INVALID`) and never builds relay hostnames itself |
| Exchange | `POST {tunnelOrigin}/_taku/session/exchange`, `DPoP` (no `ath`), `{bootstrapCode}` | Returns the machine session token, kept **in memory only** (`expiresIn`, clamped to 30–3600 s, default 900) |
| Refresh | `POST {tunnelOrigin}/_taku/session/refresh`, `Authorization: DPoP <token>`, `DPoP` with `ath` | Runs when 120 s or less remain. If the refresh is refused, the broker bootstraps a new session |
| Relayed call | `{METHOD} {tunnelOrigin}{path}`, `Authorization: DPoP <token>`, `DPoP` with `ath`, plus the HaiPro HMAC headers | A 401 drops the session and retries once. `/_taku/*` paths are refused (`CONNECT_PATH_INVALID`) |

DPoP proof: header `{"typ":"dpop+jwt","alg":"ES256","jwk":{"kty":"EC","crv":"P-256","x","y"}}`, where `x` and `y` are 32-byte big-endian values in base64url without padding and the private `d` is never included. Claims are `htm` (uppercase), `htu` (lowercase scheme and host, non-default port, escaped path, no query or fragment, `/` for an empty path), `iat` (Unix seconds), `jti` (128 random bits) and `ath` (`base64url(SHA-256(token))` whenever a token is sent). The signature is the 64-byte IEEE P1363 `R || S` converted from Java's DER output.

Errors: `CONNECT_UNAVAILABLE`, `CONNECT_CLIENT_KEY_UNREGISTERED`, `CONNECT_ACCOUNT_TOKEN_MISSING|PERMISSIONS|INVALID`, `CONNECT_CONTROL_PLANE_UNREACHABLE`, `CONNECT_RELAY_UNREACHABLE`, `CONNECT_REGISTER_FAILED:<status>[:<code>]`, `CONNECT_BOOTSTRAP_FAILED:<status>[:<code>]` (for example `:403:MACHINE_REVOKED`), `CONNECT_EXCHANGE_FAILED:<status>[:<code>]`, `CONNECT_MACHINE_OFFLINE`, and `CONNECT_<code>` for relay-level codes on relayed calls (`MACHINE_REVOKED`, `TARGET_NOT_FOUND`, `RATE_LIMITED`, `ERR_CLOCK_SKEW`, ...).

### `remote/connect/identity`

Arguments: `register`? (node ID of a Connect node) and `deviceLabel`? (≤ 64). The call creates the device key if it doesn't exist yet. It returns `publicKeyJwk`, `jkt`, `algorithm: "ES256"`, `platform`, `createdAt`, `registrations` (`{controlPlaneUrl: {clientKeyId, registeredAt}}`) and `nodes`. Each entry in `nodes` has `{id, controlPlaneUrl, machineId, target, accountTokenReady, registered, clientKeyId?, session: {active, expiresAt?, tunnelOrigin?}}`, and `registered` is included after a registration. The call never returns the private key, the account token or a session token. Other errors: `REMOTE_NODE_NOT_FOUND`, `REMOTE_NODE_NOT_CONNECT`.

`remote/nodes` rows now also include `connect` (the same pairing status) for Connect nodes, plus `cursor` and `poll` (`{at, ok, accepted?, cursor?, error?}` from the last background pull).

### `remote/events/poll`

Arguments: `nodeId`, `limit`? (1–100, default 50) and `reset`? (start from cursor 0).

1. The phone sends `GET /v1/events?after=<cursor>&limit=<n>` with HMAC headers. The query is part of the signed path.
2. The node answers `{payload, timestamp, signature}`. `signature` is the v1 HMAC with method `RESPONSE` over the same path and `payload` (a JSON text: `{node, after, events: [{seq, timestamp, body, signature}], nextCursor, head}`). The phone verifies it, checks that `node` and `after` match, that each `seq` is strictly greater than the last, and that `nextCursor` is at least the last `seq` and no more than `max(head, after)`.
3. Each event is a ready `remote/ingest` request, signed when the node serves it. The broker passes it through `ingest`, so it gets the same signature and time-window check, `eventId` replay guard, receipt handling, `delegateRef` close and publish on `remote_bridge`.
4. The cursor is saved after each event the broker handles, and at the end it moves to `nextCursor`.

Result: `{nodeId, after, cursor, head, received, accepted, duplicates, rejected: [{seq, error}], closedWorkItems, hasMore, stopped?}`.

- An event that fails validation (for example `REMOTE_TOPIC_INVALID` or `REMOTE_TASK_UNKNOWN`) is listed in `rejected` and **skipped**, so one bad event can't block the queue.
- Any other failure (for example the event bus being unavailable) stops the pull and returns `stopped: {seq, error}`. The cursor stays on the last event that was handled, so the next pull retries from there.
- Errors: `REMOTE_POLL_LIMIT_INVALID`, `REMOTE_EVENTS_REJECTED:<status>`, `REMOTE_EVENTS_RESPONSE_INVALID`, `REMOTE_EVENTS_ORDER_INVALID`, `REMOTE_EVENTS_MISMATCH`, `REMOTE_EVENTS_CURSOR_AHEAD` (the node's `head` is behind the phone's cursor, so the node lost its queue; check, then poll with `reset: true`), plus the HMAC errors from Phase 2.

Poll works the same way for direct nodes.

Examples use the `call` helper from Phase 2 (`adb shell content call --uri content://org.agentos.assistant.open-access ...`):

```bash
call remote/connect/identity '{}'
call remote/connect/identity '{"register":"mac-mini","deviceLabel":"HaiPro phone"}'
call remote/dispatch '{"nodeId":"mac-mini","task":"template.run","input":{"template":"repo-test"},"workItemId":"wi_3"}'
call remote/events/poll '{"nodeId":"mac-mini"}'
```

## Mac side

The full setup steps are in [`flavors/haipro/bridge/README.md`](../flavors/haipro/bridge/README.md).

| Endpoint | Purpose |
| --- | --- |
| `GET /v1/events?after=<seq>&limit=<n>` | HMAC-verified pull, answered with the signed page above. `limit` is 1–100 (default 50) and a page holds about 48 KB at most |
| `POST /v1/events/emit` | HMAC-verified write of one connector event `{topic, summary?, data?, eventId?}`. Returns `{queued, seq, eventId, duplicate}`. Without an `eventId`, the ID is derived from the request signature, so a replayed request still produces one event. Events are limited to 12,000 bytes (`EVENT_TOO_LARGE`) |

The queue is SQLite (`events.sqlite3`, file `0600` in a `0700` directory) with `synchronous=FULL`. `seq` comes from `AUTOINCREMENT`, so it never repeats or goes backwards, even after pruning (`--events-retain`, default 10,000) or a restart. Each `eventId` is stored once.

### Task templates (`template.run`)

Templates are off by default. To run one, `template.run` must be in `--tasks`, the template file must be given with `--templates-file`, and the template entry must say `"enabled": true`. Keep the template file outside every repository. The bridge refuses it if group or others can write to it.

```json
{
  "schema": "haipro.node-templates/1",
  "templates": {
    "repo-test": {
      "enabled": true,
      "description": "Run the app test suite",
      "argv": ["/usr/bin/make", "test"],
      "allowedCwds": ["/srv/src/app"],
      "defaultCwd": "/srv/src/app",
      "timeoutSeconds": 600,
      "maxOutputBytes": 65536
    }
  }
}
```

- `argv[0]` must be an absolute path. The command runs without a shell, and the caller can't add arguments.
- Task input is `{template, cwd?}`. `cwd` must resolve, after following symlinks, to an entry in `allowedCwds` or a directory below one, otherwise the dispatch fails with `403 CWD_NOT_ALLOWED`. `/` isn't accepted as an allowlist entry. Unknown templates get `403 TEMPLATE_NOT_ALLOWED`, and both refusals happen at dispatch time.
- `timeoutSeconds` is 1–3600 (default 300). On timeout the whole process group is killed. `maxOutputBytes` is 1024–1048576 (default 65536). The bridge keeps the tail of stdout up to that size and reports `truncated`.
- No `HAIPRO_*` environment variable reaches the child, so the shared secret stays with the bridge. Stdin is `/dev/null`.
- Templates run without a concurrency cap by default (`--max-running 0`). An owner may pass `--max-running N` (N > 0) for an optional cap; beyond it, dispatch answers `429 BUSY` and the task ID stays usable, so the phone can retry.
- The receipt `{status, summary, data: {template, cwd, exitCode, timedOut, durationMs, stdoutBytes, truncated, stdoutTail (≤ 2000 chars), stderrTail}}` goes into the queue. The full captured output stays on the Mac (`GET /v1/tasks/<taskId>`).

## Tests

```bash
bash system/assistant/test-haipro-host.sh        # includes HaiproConnectTest
python3 -m unittest discover -s flavors/haipro/tests -p 'test_*.py'
```

`HaiproConnectTest` runs against a fake control plane, relay and gate that check every proof the way the desktop gate does: ES256 signature, `htm`, `htu`, `iat`, `jti` replay and `ath`. It covers key persistence and permissions, DER to P1363 conversion, session cache, refresh, fallback and 401 retry, Connect node validation, relayed dispatch, and polling with cursor, tampering, skip and stop cases. A fixed signature vector for the `RESPONSE` signature is shared with `test_node_bridge_events.py`.

Upstream wiring changed in this phase: none beyond the HaiPro files. `remote/*` was already routed and `taku.root`-gated in Phase 2. The host test scripts that compile `RemoteNodeBridge.java` now also compile `ConnectRelayTransport.java`.
