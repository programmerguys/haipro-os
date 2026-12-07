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
- `engine/set {"engine": "agy" | "t3", "autoStart"?: true}` switches. Before switching to `t3` the Broker
  runs `t3-engine-ctl.sh status`. With `autoStart` it runs `start` first if needed. If the server does not
  answer, nothing is written. Switching back to `agy` is one local write that never calls T3.

Only new conversations follow the switch. A conversation keeps the engine it was created on. The Broker
records T3 conversations in `runtime/haipro/t3-threads.json`. That file holds only Taku and T3 thread ids.
T3 conversations use the normal chat task path on their own two-worker lane. Their replies stream into the
same chat and Task views as agy replies. The controller registers `/workspace` when starting the server.
New threads use that project by default and can use an explicitly configured project ID or path.

The Broker drives T3 through the controller only, using the `t3` CLI JSON interface:

```sh
t3-engine-ctl.sh cli thread list --json
t3-engine-ctl.sh cli thread start --json --title TITLE /workspace -     # message on stdin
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
