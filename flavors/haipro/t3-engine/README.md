# Pixel 9 T3 Engine

This optional installer runs the upstream T3 server on a rooted ARM64 Android
device. It uses the Android network stack and listens on `127.0.0.1:13774`.
The installer requires root ADB, outbound access to the Ubuntu package mirror
from the device, and `curl`, `shasum`, Python 3 and ADB on the host.

```sh
./install-t3-engine.sh "$ADB_SERIAL"
adb -s "$ADB_SERIAL" shell /data/local/agentos/t3-engine/t3-engine-ctl.sh start
adb -s "$ADB_SERIAL" shell /data/local/agentos/t3-engine/t3-engine-ctl.sh status
adb -s "$ADB_SERIAL" shell /data/local/agentos/t3-engine/t3-engine-ctl.sh health
adb -s "$ADB_SERIAL" shell /data/local/agentos/t3-engine/t3-engine-ctl.sh stop
```

The installer verifies pinned upstream SHA-256 digests before sending or
extracting archives. It stages a versioned Ubuntu root filesystem and
uses Android's public system roots to bootstrap APT over HTTPS. The installed
Ubuntu CA bundle is used by curl. Startup regenerates `/etc/resolv.conf` from
Android's current default network. Restart T3 after a network change to refresh
that snapshot.

The server has a private mount namespace, with read-only host procfs, sysfs
and /dev binds, a private devpts instance, and a tmpfs /tmp. The host PID view
lets T3 read the real boot ID and resolve process ownership. Stop gives the
server time to close its database before terminating remaining processes in
that namespace. Its mounts are released with the namespace. Health reports
the server PID, HTTP status, RSS, device MemAvailable, and integrity of the application SQLite database.
T3 holds a separate exclusive ownership lock in `server-owner.sqlite`.

T3 state lives under `/data/local/agentos/t3-engine/home`. Reinstallation
reuses the same release directory. A version change prepares the new root
before stopping the old server and switching versions. It preserves the
home directory. Keep a backup of home before a version change if you need
to roll back T3 database migrations.

## Broker engine switch

The HaiPro Broker can start new phone conversations on this engine instead of agy. The switch lives in
`/data/local/agentos/runtime/haipro/engine.json` (mode 0600) and is served under the `taku.root` scope as
two `haipro` actions:

- `engine/status` reports the active engine (`agy` by default), the local server's health (running, port,
  PID, HTTP status, check time) and the choices.
- `engine/set {"engine"?: "agy" | "t3", "autoStart"?: true, "includeMainThread"?: bool, "provider"?: "…",
  "model"?: "…"}` switches. Before switching to `t3` the Broker runs `t3-engine-ctl.sh status`. With
  `autoStart` it runs `start` first if needed. If the server does not answer, nothing is written. Switching
  back to `agy` is one local write that never calls T3. Without `engine`, only the other fields change and
  T3 is not called.

New threads start with an explicit provider instance and model, `--provider antigravity --model
gemini-4-neon` by default. A fresh install has no project default model, so T3 refuses `thread start`
without one. `engine/set {"provider", "model"}` changes both and stores them under `t3` in `engine.json`.
`""` means the project's default. T3 accepts `--provider` only together with `--model`, so a provider
without a model is refused (`ENGINE_MODEL_REQUIRED`). `thread send` has no model flags: a thread keeps
the model it started with.

Only new conversations follow the switch. A conversation keeps the engine it was created on, with one
exception: the main single chat. While the switch is `t3` and `includeMainThread` is on (the default), new
turns in TAKU's main conversation run on the T3 Engine. The Assistant reports which conversation that is
(`ambient/main-thread`). Its Taku id, agy session and history stay as they are. The first T3 turn starts one
T3 thread and saves the binding under `mirrors` in `t3-threads.json`. Later turns, including turns after a
Broker restart, reuse it. A turn carries the owner's personal block (soul, profile, facts and people index)
when T3 has not seen that version yet. It also carries the turns agy answered since T3 last saw the
conversation, as a bounded recap. The recap is the recent history for a new T3 thread. If the T3 thread
was deleted, the next turn starts a new one. After `engine/set {"engine": "agy"}` the next turn goes to agy
again. Agy gets the turns T3 answered as an `engineHandback` context update. A turn that is still running
on one engine finishes before the other engine takes the next turn of that conversation.

While the switch is `t3` the Broker keeps the server up. At Broker start a background thread runs
`status` and, if needed, `start`. If a turn finds the server gone (`T3 is not running`) before its message
was delivered, the Broker runs `start` once and retries the same turn. Starts are debounced to one per
30 s. If the server dies after delivery, the message is not resent. The turn fails, and the server is
restarted for the next turn. `engine/status` reports attempts and the last result under `t3.selfHeal`. The Broker
records T3 conversations in `runtime/haipro/t3-threads.json`. That file holds only Taku and T3 thread ids.
T3 conversations use the normal chat task path on their own two-worker lane. Their replies stream into the
same chat and Task views as agy replies. The controller registers `/workspace` when starting the server.
New threads use that project by default and can use an explicitly configured project ID or path.

The Broker drives T3 through the controller only, using the `t3` CLI JSON interface:

```sh
t3-engine-ctl.sh cli thread list --json
t3-engine-ctl.sh cli thread start --json --title TITLE --provider P --model M /workspace -   # message on stdin
t3-engine-ctl.sh cli thread send --json THREAD_ID -            # message on stdin
t3-engine-ctl.sh cli thread show --json --messages 20 THREAD_ID
t3-engine-ctl.sh cli thread stop|rename|archive THREAD_ID ...
```

`cli` runs `/opt/t3/t3` inside the running server's mount namespace with the server's home. It reads only
the instance record and does not take the control lock. Message text is passed only on stdin. To stream a
reply, the Broker polls `thread show` and forwards each change of the new run's reply as a delta. If the
installed CLI has no `stop`, `rename` or `archive` verb, the Broker reports `T3_ENGINE_UNSUPPORTED` and keeps
its own copy of the title and archive state.

## HaiPro Local MCP server

`mcp/haipro_local_mcp.py` is a standard MCP server (JSON-RPC 2.0 over stdio, Python standard library only).
It exposes the phone's own capabilities to the agents running inside T3. Each tool is one Broker `haipro`
action. Arguments are checked against the tool's JSON Schema before anything is sent. Unknown fields, wrong
types and out-of-range values are refused with JSON-RPC `-32602`. Broker refusals come back as tool results
with `isError: true` and the Broker's stable code.

| Group | Tools |
| --- | --- |
| Screens | `haipro_screen_list`, `haipro_screen_snapshot`, `haipro_screen_act` (click, type, press, scroll, launch, screenshot) |
| Memory and cards | `haipro_cards_search`, `haipro_cards_get`, `haipro_cards_upsert`, `haipro_facts_list`, `haipro_facts_upsert`, `haipro_self_os_get` |
| Daily, boards, deck | `haipro_daily_front`, `haipro_inkboard_list`, `haipro_pulse_get`, `haipro_pulse_set`, `haipro_goals_list` |
| Sessions and delegation | `haipro_sessions_list`, `haipro_sessions_read`, `haipro_sessions_send`, `haipro_delegate_start`, `haipro_delegate_status` |
| System | `haipro_engine_status`, `haipro_ota_status` |

By default the server calls the Broker on its abstract Unix socket `taku-agent-native`. The chroot shares
Android's network namespace, so that name is reachable, and the Broker admits root, system and shell
callers only. Alternatives are `--socket NAME` and `--bridge-command '["/path/to/bridge"]'`. The bridge
command is a JSON argv list run without a shell, which reads one request on stdin and prints the answer.

The installer copies the server and its registrar to `/data/local/agentos/t3-engine/home/.haipro/mcp/`,
which T3 sees as `/t3-home/.haipro/mcp/`. A version change keeps that copy. Releases installed before
the full `python3` package get it the next time the installer runs. Register the server with T3's
providers while T3 is running:

```sh
adb -s "$ADB_SERIAL" shell /data/local/agentos/t3-engine/t3-engine-ctl.sh mcp-register
adb -s "$ADB_SERIAL" shell /data/local/agentos/t3-engine/t3-engine-ctl.sh mcp-register --remove
```

Registration is idempotent. It writes owner-only files: `/t3-home/.haipro/mcp.json` (a plain `mcpServers`
document), a managed block in `/t3-home/.codex/config.toml`, and `mcpServers.haipro-local` in
`/t3-home/.claude.json` and `/t3-home/.gemini/settings.json`. Other content in those files is left as it
is. Pass `--targets codex,claude` to limit it. Providers pick up the server when they start their next
session.

## Optional proxy

Set `T3_HTTP_PROXY`, `T3_HTTPS_PROXY` and `T3_NO_PROXY` in the environment
of the Android root shell that invokes `start` or `restart`, or set them in
`/data/local/agentos/t3-engine/env.conf`. Create the file with `umask 077`.
It must be owned by root with mode `0600`. Use one literal `KEY=value` per
line, with no shell quoting or `export` statements. Blank lines and lines
starting with `#` are allowed. Keep the file local to the device.

Environment variables override the corresponding file values, including
explicit empty values. The controller passes both uppercase and lowercase
proxy variables into the server and its provider processes. It always adds
`127.0.0.1,localhost,::1` to the bypass list. Restart the server after changing
the proxy. Each provider must support proxy environment variables for its
own requests. The installer and the local health check use their own network
configuration.

## Providers

Provider processes run with the isolated T3 home and Linux PATH. In T3
v0.1.14, enable Antigravity in Settings → Providers, install the managed
Linux ARM64 runtime and complete the independent sign-in. The Android
`agy` build requires `/system/bin/linker64`, which is outside the Ubuntu
root. Keep the existing Android provider profile in its original runtime.
T3 also supports a Linux ARM64 Codex or Claude CLI with its own sign-in,
and custom ACP commands that can execute inside the chroot.

Upstream sources and licensing:

- [Ubuntu Base downloads and SHA256SUMS](https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/).
  Ubuntu packages carry individual licenses in `/usr/share/doc`.
- [T3 Code v0.1.14 release and ARM64 archive digest](https://github.com/pingdotgg/t3code/releases/tag/v0.1.14).
  [T3 Code source license](https://github.com/pingdotgg/t3code/blob/v0.1.14/LICENSE) is MIT.
- [Upstream provider setup](https://github.com/pingdotgg/t3code/blob/v0.1.14/docs/user/install.md#providers).
