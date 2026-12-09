# HaiPro Connect: self-hosted control plane, relay and desktop daemon

HaiPro Connect lets the HaiPro OS phone reach services that listen only on a desktop's `127.0.0.1` (the [HaiPro node bridge](../flavors/haipro/bridge/README.md) in particular) from anywhere, through one HTTPS endpoint you run yourself. The desktop needs no port forwarding, VPN or public certificate: its daemon dials **out** to your relay and keeps that tunnel open.

It is a clean-room Go implementation of the Connect client contract that the phone broker already speaks ([`ConnectRelayTransport`](../system/assistant/broker/org/agentos/lab/ConnectRelayTransport.java), documented in [`haipro-phase4.md`](haipro-phase4.md)). Nothing on the phone changes: point a `"transport": "connect"` node's `controlPlaneUrl` at your server.

Source: [`flavors/haipro/connect/`](../flavors/haipro/connect/) (its own Go module, outside the root build). Quick start in Chinese: [`flavors/haipro/connect/README.md`](../flavors/haipro/connect/README.md).

## Components

| Piece | Binary / package | Role |
| --- | --- | --- |
| Control plane | `haipro-connect-server` · `internal/server` | Accounts (bearer tokens, stored hashed), phone client keys (P-256 JWK), desktop machines (Ed25519), one-time session bootstrap codes, revocation |
| Relay | `haipro-connect-server` · `internal/server/session.go`, `internal/server/tcp.go`, `internal/relay` | `/_taku/session/{exchange,refresh,revoke}`, DPoP-checked forwarding of every other path through the machine's tunnel, and the raw TCP endpoint `/_taku/tcp/{machineId}/{target}` |
| Desktop daemon | `haipro-connect serve` · `internal/daemon` | Outbound WebSocket tunnel, Ed25519 handshake, yamux streams, exponential backoff with jitter, `status.json` |
| Loopback gate | `internal/gate` | Target allowlist (`http://` or `tcp://` to `127.0.0.1` / `::1` literals only), second token + DPoP check, header hygiene, raw TCP streams with limits |
| TCP client | `haipro-connect proxy` · `internal/client`, `internal/tcpbridge` | Go client of the phone contract (client key, bootstrap, exchange) that bridges stdin/stdout (`ssh -o ProxyCommand`) or a local loopback port to a machine's `tcp://` target |
| Shared security | `internal/crypto`, `internal/protocol` | JWK + RFC 7638 thumbprints, RFC 9449 DPoP (ES256), Ed25519 identities, EdDSA session tokens, replay cache, wire types |
| Persistence | `internal/store` | One `state.json` (0600, atomic write + fsync + rename, cross-process `flock`) |

External Go dependencies: `github.com/coder/websocket` and `github.com/hashicorp/yamux` (both without transitive dependencies). No database and no cloud service.

```mermaid
flowchart LR
  P[Phone broker\nConnectRelayTransport] -- "HTTPS + DPoP" --> S[haipro-connect-server\ncontrol plane + relay]
  D[haipro-connect serve\ndaemon + gate] -- "outbound WSS tunnel\n(Ed25519 handshake, yamux)" --> S
  D -- "http://127.0.0.1:8787" --> B[haipro-node-bridge.py]
  C[haipro-connect proxy\nssh ProxyCommand] -- "WSS + DPoP\n/_taku/tcp/…" --> S
  D -- "tcp://127.0.0.1:2222" --> H[sshd / dropbear]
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

**Tunnel handshake.** The server sends `{"type":"challenge","version":1,"nonce"}` (32 random bytes). The daemon answers `{"type":"hello","version":1,"machineId","nonce","targets":[…],"signature"}`, where the signature is Ed25519 over `"haipro-connect-tunnel-v1\n" + machineId + "\n" + nonce + "\n" + serverOrigin + "\n" + sortedTargets.join(",")`. Binding the server origin stops a handshake from being replayed to another server, and binding the targets stops a relay from widening them. The server answers `welcome` or `reject` with a code.

**Tunnel epoch (make-before-break).** A current server adds `"features":["tunnel-epoch"]` to the challenge. A daemon that sees it sends `"epoch"` (a monotonic number: max(wall clock in ns, last epoch + 1), with the last epoch persisted in the daemon's state directory as `tunnel-epoch`, so it grows across restarts even when the clock steps back, and is never 0) and signs `"haipro-connect-tunnel-v1+epoch\n" + machineId + "\n" + nonce + "\n" + serverOrigin + "\n" + sortedTargets.join(",") + "\n" + epoch` instead, so a relay cannot reorder tunnels the daemon did not order. A hello whose epoch is not higher than the live tunnel's is refused with `TUNNEL_EPOCH_STALE`. A higher epoch becomes the route for every new stream at once, while the older tunnel keeps serving the streams already on it (an open SSE response, a long request, a raw TCP session) and is closed when the last one ends, or after the relay's drain timeout (30 s). `haipro-connect serve` rotates on `SIGHUP` (`Daemon.Rotate`): it dials and authenticates the new tunnel while the old one keeps working, and if the new one cannot be made, nothing changes. Without the feature on either side (an older server or daemon), the newest tunnel of a machine replaces the older one at once, as before; but a legacy (epoch 0) hello that replaces a live epoch tunnel drains it like a rotation, so the streams in flight on it are never cut. `Daemon.Rotate` without a live tunnel answers "no live tunnel" at once.

**Streams.** The WebSocket then carries a yamux session (keepalive every 20 s). The relay opens one stream per request and writes a length-prefixed JSON `StreamRequest {method, target, requestUri, header, bodyLength}` followed by exactly `bodyLength` bytes. The daemon answers with a `StreamResponse {status, header}` frame and streams the body until it closes the stream. The relay flushes every chunk, so server-sent events reach the phone as they are produced. If the phone disconnects, the relay closes the stream and the daemon cancels the local request.

## Raw TCP forwarding (`tcp://` targets, `haipro-connect proxy`)

A machine can also expose a loopback **TCP** port, for example an SSH server, to authorized clients. Nothing is open by default: the owner registers each port by name, and a name serves either HTTP or TCP, never both.

```bash
haipro-connect targets add ssh tcp://127.0.0.1:2222   # only tcp://127.0.0.1:PORT or tcp://[::1]:PORT
```

| Hop | Wire format |
| --- | --- |
| Client → relay | `GET {tunnelOrigin}/_taku/tcp/{machineId}/{target}` as a WebSocket upgrade, with `Authorization: DPoP <machine session token>` and a `DPoP` proof (with `ath`) for exactly that method and URL. The session comes from the usual client-key registration, bootstrap and exchange, and must be for this machine and this target. Every refusal happens **before** the upgrade, as a normal JSON error (`ERR_UNAUTHORIZED`, `ERR_REPLAY_DETECTED`, `ERR_FORBIDDEN_TARGET`, `TARGET_NOT_FOUND`, `MACHINE_OFFLINE`, `TARGET_UNREACHABLE`, `RATE_LIMITED`, …). After the upgrade, binary messages carry bytes and the text message `{"type":"eof"}` is a half-close |
| Relay → daemon | A new yamux stream headed by the same `StreamRequest` frame plus `"kind":"tcp"`: `method: GET`, `requestUri` = the TCP path, `bodyLength: 0`, and only the client's `Authorization` and `DPoP` headers. The gate answers a `StreamResponse`: `200` means the loopback socket is open and the stream is raw bytes from then on (closing a yamux stream is a half-close); any other status is followed by the JSON error body |
| Gate → service | A plain TCP connection to the registered loopback port. End of input in either direction is passed on as a half-close (`CloseWrite`), so protocols that shut one side first keep working |

**Compatibility.** HTTP frames are unchanged (`kind` is omitted), so old phones, relays and daemons keep working. An old daemon never advertises a `tcp://` target (its target file loader refuses the scheme), so the relay answers `TARGET_NOT_FOUND`. If an old gate did receive a TCP frame, it would treat `/_taku/tcp/…` as a reserved HTTP path and answer `400`, never `200`.

**Security.**

- The gate verifies the session token and the client's DPoP proof itself, including the path. A compromised relay therefore cannot open a TCP stream on its own, or move a client's stream to another machine, target or port.
- Session parties are re-checked while a connection is open: revoking the client key, the account or the machine cuts it immediately (or within the 30 s sweep when done from the admin CLI), and so does `/_taku/session/revoke` for its own session. Rotating a session with refresh does not cut connections that are already open.
- Limits: 32 concurrent TCP connections per machine at the relay, 64 per gate, and an idle timeout (30 min by default; `-tcp-idle-timeout` on the server, `TCPIdleTimeout` on the gate). Gate dials time out after 5 s, and every hop releases both sockets when either side fails.
- WebSocket upgrades that carry an `Origin` header for another host are refused, so a browser page cannot use the endpoint.

### `haipro-connect proxy`

```text
haipro-connect proxy -machine <machine-id-or-name> [-target ssh] [-listen 127.0.0.1:<port>]
                     [-server https://connect.example.com] [-account-token-file FILE]
                     [-client-key-file FILE] [-ca-file FILE] [-idle-timeout D] [-v]
```

| Setting | Flag / environment variable | Default |
| --- | --- | --- |
| Control plane | `-server` / `HAIPRO_CONNECT_SERVER` | the `server` in `<dir>/config.json` if this machine runs a daemon |
| Account token | `-account-token-file` / `HAIPRO_CONNECT_ACCOUNT_TOKEN_FILE` | `<dir>/account.token` (must be `0600`) |
| Client key | `-client-key-file` / `HAIPRO_CONNECT_CLIENT_KEY_FILE` | `<dir>/client-key.json`, a P-256 key created `0600` on first use and registered like a phone key (it shows up in `GET /connect/v1/client-keys` and can be revoked there) |
| CA bundle | `-ca-file` / `HAIPRO_CONNECT_CA_FILE` | system roots |
| Machine, target | `-machine` / `HAIPRO_CONNECT_MACHINE`, `-target` / `HAIPRO_CONNECT_TARGET` | target `ssh`; the machine may be given by ID or by unique name |
| DNS servers | `HAIPRO_CONNECT_DNS` (also used by `serve`) | system resolver |

`<dir>` is `-dir`, `$HAIPRO_CONNECT_DIR` or `~/.haipro-connect`. Without `-listen`, the proxy joins stdin and stdout to the remote port and exits when the connection ends, which is the contract `ssh -o ProxyCommand` expects. With `-listen`, it serves a loopback port (non-loopback addresses are refused) and opens one tunnel per accepted connection, so ADB over TCP, `rsync`, `scp` or any other local tool can reuse the mapping. Neither the account token nor the private key is ever logged.

```sshconfig
# ~/.ssh/config on the Mac (placeholders)
Host pixel9
  User root
  ProxyCommand haipro-connect proxy -server https://connect.example.com -account-token-file ~/.haipro-connect/owner.token -machine pixel9 -target ssh
  ServerAliveInterval 30
```

`ssh pixel9` then reaches the phone wherever it is. `ServerAliveInterval` keeps idle sessions inside the idle timeout and through reverse proxies that close quiet WebSockets (nginx closes them after 60 s by default).

### Pixel 9 (or any Linux/Android box) as a machine

1. Build static binaries: `GOOS=android GOARCH=arm64 CGO_ENABLED=0 go build -trimpath -o out/ ./cmd/haipro-connect` (or `GOOS=linux GOARCH=arm64`, a fully static ELF that also runs on Android). Both use only Go's standard library plus the two Go dependencies above.
2. Copy `haipro-connect` to the device, for example `adb push haipro-connect /data/local/tmp/`, and pick an owner-only state directory, for example `HAIPRO_CONNECT_DIR=/data/local/tmp/haipro-connect`.
3. Run an SSH server that listens on loopback only, for example dropbear (`dropbear -F -E -p 127.0.0.1:2222 -r <host key> -s`, keys only) or OpenSSH `sshd` with `ListenAddress 127.0.0.1` and `Port 2222`. Put the Mac's public key into its `authorized_keys`.
4. `haipro-connect keygen`, `haipro-connect register -server https://connect.example.com -account-token-file <token file> -name pixel9`, `haipro-connect targets add ssh tcp://127.0.0.1:2222`, `haipro-connect targets check`, then `haipro-connect serve` under your init or service manager of choice.
5. DNS: a static Go binary on Android reads `/etc/resolv.conf`. HaiPro OS images ship one that points at their local resolver bridge. On stock Android there is none, so set `HAIPRO_CONNECT_DNS=<resolver IP>[,<resolver IP>]` (the active network's servers are listed by `dumpsys connectivity`).
6. On the Mac, run `ssh pixel9` with the configuration above. For ADB over TCP, register `haipro-connect targets add adb tcp://127.0.0.1:5555` on the phone, then run `haipro-connect proxy -machine pixel9 -target adb -listen 127.0.0.1:5555` and `adb connect 127.0.0.1:5555` on the Mac.

## Security boundaries

- **Loopback only.** A target URL must be `http://127.0.0.1:<port>` or `http://[::1]:<port>`: no hostnames (DNS could point `localhost` elsewhere), no other `127/8` address, no path, query or credentials. The gate's dialer refuses any non-loopback address and checks the connected peer again. Environment proxies are ignored, and redirects are returned to the phone instead of being followed.
- **End to end.** The gate verifies the session token against the server key pinned at registration and verifies the phone's DPoP proof itself, including `htu` built from the token's audience. A relay therefore cannot replay a request, move it to another path, method, machine or target, or inject requests without the phone's private key. The gate then removes `Authorization`, `DPoP`, `Cookie`, `Forwarded`/`X-Forwarded-*` and hop-by-hop headers. The HaiPro HMAC headers pass through untouched, so the bridge still authenticates the phone independently of Connect.
- **Secrets at rest.** The server key, the state file and the daemon identity, config and targets are `0600` in `0700` directories, written atomically, and refused when group or other users can access them. Account tokens are stored only as SHA-256 hashes and shown once. No secret is logged (the four-way test checks the logs).
- **Limits.** Relayed bodies are capped at 8 MiB (relay) and 16 MiB (daemon). Frame headers are capped at 256 KiB. There are per-client token buckets on the control plane (10 req/s) and the relay (50 req/s), a bootstrap limit per account, and a bounded pending-code table.
- **Raw TCP.** `tcp://` targets follow the same loopback-literal rules (port 1–65535, no path), are opt-in per port, and are verified end to end like HTTP requests. See [Raw TCP forwarding](#raw-tcp-forwarding-tcp-targets-haipro-connect-proxy).
- **Known limits.** The replay cache and bootstrap codes are in memory, so a server restart forgets them: codes become invalid, and a proof captured in the last 60 s before a restart could be replayed once (sessions survive restarts). Phones must bootstrap only after the daemon has connected at least once, because the server learns targets from the handshake. Running behind a reverse proxy requires WebSocket pass-through for `/connect/v1/tunnel` and, for raw TCP, `/_taku/tcp/`.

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
bin/haipro-connect targets add ssh tcp://127.0.0.1:22   # optional: raw TCP, see below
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

- **Unit tests.** DPoP signing and verification (signature, `typ`/`alg`, `htm`, `htu`, `iat` both ways, `ath` present/absent/wrong, `jkt` pinning, replay, malformed and oversized proofs), JWK validation (off-curve points, private members, padding), RFC 7638 thumbprints, Ed25519 identity files and modes, session tokens (expiry, audience, wrong key, forged claims), the replay cache failing closed, the store (persistence, hashing, idempotency, cross-account isolation, revocations, cross-process reload without lost updates, refusal of loose or corrupt files), the gate (URL allowlist, dialer, redirects, header stripping, wrong machine/target, moved proofs, replays, rogue server keys), tunnel handshake refusals (wrong key, unknown/revoked machine, stale nonce, altered targets, other-server signature, version, stale or equal tunnel epoch, an epoch claimed under a v1 signature), make-before-break rotation (an in-flight stream finishes on the replaced tunnel, which is closed once idle; a legacy daemon still replaces at once but drains an epoch tunnel's in-flight streams; epoch persistence across restarts and clock steps; 5 rotations under continuous load with zero failed requests and an SSE response that outlives all of them), request routing, error envelopes, rate limits and backoff.
- **Raw TCP.** Target URL allowlist for `tcp://` (loopback literals only, port 0 / out of range / non-canonical ports, paths, credentials, queries, v4-mapped and unspecified addresses refused), gate verification of TCP frames (machine, target, path, method, body, replay, expiry, cross-kind use in both directions), per-gate stream limit and idle timeout, half-close propagation and abort in `tcpbridge`, WebSocket framing, a relay talking to an older gate, client-key files, the `HAIPRO_CONNECT_DNS` override, and additive `kind` framing.
- **In-process integration** (`internal/e2e`, TLS). Relayed POST/GET with header and body checks, server-sent events streamed before completion, replay and binding failures, single-use key-bound bootstrap codes, refresh rotation and session revoke, client-key and machine revocation (the daemon stops), automatic reconnect after the server drops the tunnel, offline `503`, an unreachable target, 32 concurrent requests and cross-account isolation. Raw TCP: a 16 MiB binary echo through a mock sshd that speaks first, ending only when the half-close has crossed every hop, 12 concurrent connections, relayed HTTP still working next to TCP, refusals (wrong account token, unregistered target, an `http://` target, missing credentials, a session moved to another target, machine or path, a replayed proof, a plain GET, an offline machine), a live connection cut by client-key revocation, a dropped tunnel reported as an error instead of a clean close, the per-machine limit, and the real `haipro-connect` binary in stdin/stdout and `-listen` modes.
- **Four-way acceptance** (`e2e/four_way.py`). Builds both binaries, starts the server with a development certificate, the real bridge, and the daemon (`keygen`, `register`, `targets add`/`check`, `serve`), emits a connector event with the bridge CLI, then compiles the phone broker sources unchanged and runs [`ConnectFourWayE2E`](../flavors/haipro/connect/e2e/ConnectFourWayE2E.java). The driver uses `HaiproControl` with `RemoteNodeBridge.HTTP` to run `remote/connect/identity` registration, a relayed `/health`, `remote/dispatch` of `echo`, and `remote/events/poll` until the echo receipt closes its work item and the connector event arrives. It then checks that the cursor persisted and that no secret appeared in any log, and removes its temporary directory with `shutil.rmtree`.
