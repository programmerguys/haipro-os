# HaiPro Connect: self-hosted control plane, relay and desktop daemon

HaiPro Connect lets the HaiPro OS phone reach services that listen only on a desktop's `127.0.0.1` (the [HaiPro node bridge](../flavors/haipro/bridge/README.md) in particular) from anywhere, through one HTTPS endpoint you run yourself. The desktop needs no port forwarding, VPN or public certificate: its daemon dials **out** to your relay and keeps that tunnel open.

It is a clean-room Go implementation of the Connect client contract that the phone broker already speaks ([`ConnectRelayTransport`](../system/assistant/broker/org/agentos/lab/ConnectRelayTransport.java), documented in [`haipro-phase4.md`](haipro-phase4.md)). Nothing on the phone changes: point a `"transport": "connect"` node's `controlPlaneUrl` at your server.

Source: [`flavors/haipro/connect/`](../flavors/haipro/connect/) (its own Go module, outside the root build). Quick start in Chinese: [`flavors/haipro/connect/README.md`](../flavors/haipro/connect/README.md).

## Components

| Piece | Binary / package | Role |
| --- | --- | --- |
| Control plane | `haipro-connect-server` · `internal/server` | Accounts (bearer tokens, stored hashed), phone client keys (P-256 JWK), desktop machines (Ed25519), one-time session bootstrap codes, revocation |
| Relay | `haipro-connect-server` · `internal/server/session.go`, `internal/relay` | `/_taku/session/{exchange,refresh,revoke}`, DPoP-checked forwarding of every other path through the machine's tunnel |
| Desktop daemon | `haipro-connect serve` · `internal/daemon` | Outbound WebSocket tunnel, Ed25519 handshake, yamux streams, exponential backoff with jitter, `status.json` |
| Loopback gate | `internal/gate` | Target allowlist (`127.0.0.1` / `::1` literals only), second token + DPoP check, header hygiene |
| Shared security | `internal/crypto`, `internal/protocol` | JWK + RFC 7638 thumbprints, RFC 9449 DPoP (ES256), Ed25519 identities, EdDSA session tokens, replay cache, wire types |
| Persistence | `internal/store` | One `state.json` (0600, atomic write + fsync + rename, cross-process `flock`) |

External Go dependencies: `github.com/coder/websocket` and `github.com/hashicorp/yamux` (both without transitive dependencies). No database and no cloud service.

```mermaid
flowchart LR
  P[Phone broker\nConnectRelayTransport] -- "HTTPS + DPoP" --> S[haipro-connect-server\ncontrol plane + relay]
  D[haipro-connect serve\ndaemon + gate] -- "outbound WSS tunnel\n(Ed25519 handshake, yamux)" --> S
  D -- "http://127.0.0.1:8787" --> B[haipro-node-bridge.py]
```

## Phone-facing contract (unchanged from Phase 4)

| Step | Request | Server behaviour |
| --- | --- | --- |
| Register | `POST /connect/v1/client-keys`, `Authorization: Bearer <account token>`, `{platform, deviceLabel, publicKeyJwk}` | Validates a public P-256 JWK on the curve (`d` refused), idempotent per account and thumbprint; answers `{clientKey: {id, dpopJkt, platform, deviceLabel, createdAt}}`. A revoked key cannot be re-registered (`403 CLIENT_KEY_REVOKED`) |
| Bootstrap | `POST /connect/v1/machines/{machineId}/session-bootstrap`, `{clientKeyId, target}` | Machine and key must belong to the account and be active; the target must be one the machine advertised (`404 TARGET_NOT_FOUND`). Answers `{tunnelOrigin, bootstrapCode, target, machineId, expiresIn: 60}`. Codes are single-use, bound to the client key's thumbprint, kept in memory only |
| Exchange | `POST {tunnelOrigin}/_taku/session/exchange`, `DPoP` (no `ath`), `{bootstrapCode}` | Proof key must equal the registered key. The code is consumed by any attempt. Answers `{machineSessionToken, tokenType: "DPoP", expiresIn: 900, machineId, target}` |
| Refresh | `POST {tunnelOrigin}/_taku/session/refresh`, `Authorization: DPoP <token>`, `DPoP` with `ath` | Issues a new token and revokes the old one (rotation) |
| Revoke | `POST {tunnelOrigin}/_taku/session/revoke` (same auth) | Ends the session |
| Relayed call | `{METHOD} {tunnelOrigin}{path}`, `Authorization: DPoP <token>`, `DPoP` with `ath` | Verified, then forwarded to the session's machine and target; the path and query are passed verbatim |

**DPoP checks** (relay, and again at the gate): compact JWS with `typ: dpop+jwt`, `alg: ES256`, a public P-256 `jwk`; 64-byte `R || S` signature; `htm` equals the method; `htu` equals the tunnel origin plus the raw request path (lowercase scheme/host, no default port, no query); `iat` within ±60 s at the relay (±120 s at the gate) or `ERR_CLOCK_SKEW`; `ath = base64url(SHA-256(token))` whenever a token is sent and never otherwise; the proof key's RFC 7638 thumbprint must equal the token's `cnf.jkt`; `jti` is single-use (`ERR_REPLAY_DETECTED`). The replay cache fails closed when full.

**Machine session tokens** are EdDSA JWTs (`typ: at+jwt`, `kid` = server key id) with `sub` (machine), `aud` (tunnel origin), `tgt` (target), `cid` (client key), `acc` (account), `cnf.jkt`, `iat`, `exp`, `jti`. On every request the relay also re-checks that the account, client key and machine are still active, so revocation takes effect immediately rather than at expiry.

**Errors** are `{"error": {"code", "message"}}`, the shape `ConnectRelayTransport.errorCode` reads. Relay-level codes the phone acts on: `ERR_UNAUTHORIZED` (401: drop the session and bootstrap again), `ERR_REPLAY_DETECTED`, `ERR_CLOCK_SKEW`, `MACHINE_OFFLINE` (503), `MACHINE_REVOKED` (403), `MACHINE_SUSPENDED` (account disabled), `TARGET_NOT_FOUND` (404), `ERR_FORBIDDEN_TARGET` (403, from the gate), `RATE_LIMITED` (429). Others: `BOOTSTRAP_CODE_INVALID`, `CLIENT_KEY_REVOKED`, `TARGET_UNREACHABLE` (502: the local service is down), `PAYLOAD_TOO_LARGE`, `BAD_REQUEST`, `NOT_FOUND`.

## Desktop-facing contract

| Endpoint | Purpose |
| --- | --- |
| `POST /connect/v1/machines` (Bearer) `{name, publicKey}` | Register a machine's Ed25519 key (base64url). Idempotent on the key. Answers `{machine, serverKey: {kid, publicKey}, tunnelOrigin}`; the daemon pins `serverKey` |
| `GET /connect/v1/machines`, `GET /connect/v1/machines/{id}` (Bearer) | List with `online`, `targets`, `lastSeenAt` |
| `POST /connect/v1/machines/{id}/revoke` (Bearer) | Revoke; the tunnel is closed and the daemon stops (it does not retry a revoked machine) |
| `GET /connect/v1/client-keys`, `DELETE /connect/v1/client-keys/{id}` (or `POST …/{id}/revoke`) | Phone keys |
| `GET /connect/v1/tunnel` (WebSocket) | Daemon tunnel |
| `GET /healthz` | Liveness |

**Tunnel handshake.** The server sends `{"type":"challenge","version":1,"nonce"}` (32 random bytes). The daemon answers `{"type":"hello","version":1,"machineId","nonce","targets":[…],"signature"}`, where the signature is Ed25519 over `"haipro-connect-tunnel-v1\n" + machineId + "\n" + nonce + "\n" + serverOrigin + "\n" + sortedTargets.join(",")`. Binding the server origin stops a handshake from being replayed to another server, and binding the targets stops a relay from widening them. The server answers `welcome` or `reject` with a code. The newest tunnel of a machine replaces the older one.

**Streams.** The WebSocket then carries a yamux session (keepalive every 20 s). The relay opens one stream per request and writes a length-prefixed JSON `StreamRequest {method, target, requestUri, header, bodyLength}` followed by exactly `bodyLength` bytes. The daemon answers with a `StreamResponse {status, header}` frame and streams the body until it closes the stream. The relay flushes every chunk, so server-sent events reach the phone as they are produced. If the phone disconnects, the relay closes the stream and the daemon cancels the local request.

## Security boundaries

- **Loopback only.** A target URL must be `http://127.0.0.1:<port>` or `http://[::1]:<port>`: no hostnames (DNS could point `localhost` elsewhere), no other `127/8` address, no path, query or credentials. The gate's dialer refuses any non-loopback address and checks the connected peer again. Environment proxies are ignored, and redirects are returned to the phone instead of being followed.
- **End to end.** The gate verifies the session token against the server key pinned at registration and verifies the phone's DPoP proof itself, including `htu` built from the token's audience. A relay therefore cannot replay a request, move it to another path, method, machine or target, or inject requests without the phone's private key. The gate then removes `Authorization`, `DPoP`, `Cookie`, `Forwarded`/`X-Forwarded-*` and hop-by-hop headers. The HaiPro HMAC headers pass through untouched, so the bridge still authenticates the phone independently of Connect.
- **Secrets at rest.** The server key, the state file and the daemon identity, config and targets are `0600` in `0700` directories, written atomically, and refused when group or other users can access them. Account tokens are stored only as SHA-256 hashes and shown once. No secret is logged (the four-way test checks the logs).
- **Limits.** Relayed bodies are capped at 8 MiB (relay) and 16 MiB (daemon). Frame headers are capped at 256 KiB. There are per-client token buckets on the control plane (10 req/s) and the relay (50 req/s), a bootstrap limit per account, and a bounded pending-code table.
- **Known limits.** The replay cache and bootstrap codes are in memory, so a server restart forgets them: codes become invalid, and a proof captured in the last 60 s before a restart could be replayed once (sessions survive restarts). Phones must bootstrap only after the daemon has connected at least once, because the server learns targets from the handshake. Running behind a reverse proxy requires WebSocket pass-through for `/connect/v1/tunnel`.

## Deploying

```bash
cd flavors/haipro/connect
go build -o bin/ ./cmd/...

# Server (behind DNS for connect.example.com, real certificate)
bin/haipro-connect-server account create -state-dir /var/lib/haipro-connect -name owner -token-file ./owner.token
bin/haipro-connect-server serve -state-dir /var/lib/haipro-connect \
  -public-url https://connect.example.com -listen :443 -tls-cert fullchain.pem -tls-key privkey.pem
# or behind Caddy/nginx terminating TLS: -plain-http -listen 127.0.0.1:8080 -trust-forwarded-for

# Desktop (Mac mini)
bin/haipro-connect keygen
bin/haipro-connect register -server https://connect.example.com -account-token-file ./owner.token -name mac-mini
bin/haipro-connect targets add haipro http://127.0.0.1:8787
bin/haipro-connect targets check
bin/haipro-connect serve            # run under launchd/systemd for persistence
bin/haipro-connect status -account-token-file ./owner.token
```

A separate relay hostname is optional (`-tunnel-origin https://relay.example.com`, with `-relay-listen` for a second listener, or host-based routing on one listener). With a single origin, the server sends DPoP-authorized requests and every path outside `/connect/` and `/healthz` to the relay.

On the phone, copy the account token to `/data/local/agentos/runtime/haipro/secrets/connect-account.token` (`0600`) and configure the node as in [`haipro-phase4.md`](haipro-phase4.md#connect-node-configuration), with `"controlPlaneUrl": "https://connect.example.com"`, the `machineId` printed by `register`, and `"target": "haipro"`. Then call `remote/connect/identity` with `{"register": "<node id>"}` once.

Admin commands (`account`, `machines`, `client-keys` with `list` / `revoke`) work on the state directory while the server runs: writes take a file lock, and the server reloads changed state before its next read. Machines revoked from the CLI are disconnected within 30 s.

## Tests

```bash
cd flavors/haipro/connect
go test -race ./...                       # unit + in-process integration
python3 e2e/four_way.py                   # real processes: Java -> Go server -> Go daemon -> Python bridge
```

- **Unit tests.** DPoP signing and verification (signature, `typ`/`alg`, `htm`, `htu`, `iat` both ways, `ath` present/absent/wrong, `jkt` pinning, replay, malformed and oversized proofs), JWK validation (off-curve points, private members, padding), RFC 7638 thumbprints, Ed25519 identity files and modes, session tokens (expiry, audience, wrong key, forged claims), the replay cache failing closed, the store (persistence, hashing, idempotency, cross-account isolation, revocations, cross-process reload without lost updates, refusal of loose or corrupt files), the gate (URL allowlist, dialer, redirects, header stripping, wrong machine/target, moved proofs, replays, rogue server keys), tunnel handshake refusals (wrong key, unknown/revoked machine, stale nonce, altered targets, other-server signature, version), request routing, error envelopes, rate limits and backoff.
- **In-process integration** (`internal/e2e`, TLS). Relayed POST/GET with header and body checks, server-sent events streamed before completion, replay and binding failures, single-use key-bound bootstrap codes, refresh rotation and session revoke, client-key and machine revocation (the daemon stops), automatic reconnect after the server drops the tunnel, offline `503`, an unreachable target, 32 concurrent requests and cross-account isolation.
- **Four-way acceptance** (`e2e/four_way.py`). Builds both binaries, starts the server with a development certificate, the real bridge, and the daemon (`keygen`, `register`, `targets add`/`check`, `serve`), emits a connector event with the bridge CLI, then compiles the phone broker sources unchanged and runs [`ConnectFourWayE2E`](../flavors/haipro/connect/e2e/ConnectFourWayE2E.java). The driver uses `HaiproControl` with `RemoteNodeBridge.HTTP` to run `remote/connect/identity` registration, a relayed `/health`, `remote/dispatch` of `echo`, and `remote/events/poll` until the echo receipt closes its work item and the connector event arrives. It then checks that the cursor persisted and that no secret appeared in any log, and removes its temporary directory with `shutil.rmtree`.
