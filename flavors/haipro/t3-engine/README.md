# Pixel 9 T3 Engine Phase 1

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

Provider processes are launched from the isolated T3 home and its Linux
PATH. For Claude or Codex, install the corresponding Linux ARM64 CLI and
authorize it within this home. For Gemini, select a supported adapter or
a Linux ARM64 ACP agent that supports Gemini and authorize that agent.
Provider availability depends on the installed CLI and authentication.

Upstream sources and licensing:

- [Ubuntu Base downloads and SHA256SUMS](https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/).
  Ubuntu packages carry individual licenses in `/usr/share/doc`.
- [T3 Code v0.1.14 release and ARM64 archive digest](https://github.com/pingdotgg/t3code/releases/tag/v0.1.14).
  [T3 Code source license](https://github.com/pingdotgg/t3code/blob/v0.1.14/LICENSE) is MIT.
- [Upstream provider setup](https://github.com/pingdotgg/t3code/blob/v0.1.14/docs/user/install.md#providers).
