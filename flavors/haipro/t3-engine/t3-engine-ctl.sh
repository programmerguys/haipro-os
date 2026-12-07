#!/system/bin/sh
set -eu
umask 077
base=/data/local/agentos/t3-engine
self=$base/t3-engine-ctl.sh
url=http://127.0.0.1:13774/
workspace=/workspace
die() { echo "$*" >&2; exit 1; }

sync_dns() {
    dumpsys connectivity | awk '
        /Active default network:/ { id = $NF }
        id && index($0, "network{" id "}") && /DnsAddresses:/ {
            sub(/^.*DnsAddresses: \[/, ""); sub(/\].*$/, "")
            n = split($0, addresses, ",")
            for (i = 1; i <= n; i++) {
                gsub(/^[[:space:]\/]+|[[:space:]]+$/, "", addresses[i])
                if (addresses[i] ~ /^[[:xdigit:].:]+$/) print "nameserver " addresses[i]
            }
            id = ""
        }' > "$root/etc/resolv.conf.new"
    [ -s "$root/etc/resolv.conf.new" ] || die "Android default network has no DNS servers"
    mv "$root/etc/resolv.conf.new" "$root/etc/resolv.conf"
}

run_linux() {
    program=$1
    shift
    "$root/lib/ld-linux-aarch64.so.1" --library-path "$root/lib/aarch64-linux-gnu" \
        "$root/usr/bin/$program" "$@"
}

bind_ro() {
    run_linux mount -o bind "$1" "$2"
    run_linux mount -o remount,bind,ro "$1" "$2"
}

sandbox() {
    run_linux mount --make-rprivate /
    sync_dns
    bind_ro /proc "$root/proc"
    bind_ro /sys "$root/sys"
    run_linux mount -o bind /dev "$root/dev"
    run_linux mount -t devpts -o newinstance,ptmxmode=0666,mode=0620 devpts "$root/dev/pts"
    run_linux mount -o bind "$root/dev/pts/ptmx" "$root/dev/ptmx"
    run_linux mount -o remount,bind,ro /dev "$root/dev"
    run_linux mount -t tmpfs -o mode=1777,nosuid,nodev tmpfs "$root/tmp"
}

load_proxy() {
    config=$base/env.conf
    if [ -e "$config" ] || [ -L "$config" ]; then
        [ -f "$config" ] && [ ! -L "$config" ] &&
            [ "$(stat -c '%u:%a' "$config")" = 0:600 ] ||
            die "env.conf must be a root-owned regular file with mode 0600"
        # Parse literal KEY=value lines. Never execute file contents.
        while IFS= read -r line || [ -n "$line" ]; do
            case "$line" in
                ''|'#'*) ;;
                T3_HTTP_PROXY=*) proxy_http=${line#*=} ;;
                T3_HTTPS_PROXY=*) proxy_https=${line#*=} ;;
                T3_NO_PROXY=*) proxy_bypass=${line#*=} ;;
                *) die "Invalid entry in env.conf" ;;
            esac
        done < "$config"
    fi
    proxy_http=${T3_HTTP_PROXY-${proxy_http:-}}
    proxy_https=${T3_HTTPS_PROXY-${proxy_https:-}}
    proxy_bypass=${T3_NO_PROXY-${proxy_bypass:-}}
    proxy_bypass="127.0.0.1,localhost,::1${proxy_bypass:+,$proxy_bypass}"
}

inside() {
    chroot "$root" /usr/bin/env -i HOME=/t3-home PATH=/usr/local/bin:/usr/bin:/bin LANG=C.UTF-8 "$@"
}

if [ "${1:-}" = __bootstrap ]; then
    root=$2
    sandbox
    cat /system/etc/security/cacerts/* > "$root/tmp/android-ca.pem"
    chmod 644 "$root/tmp/android-ca.pem"
    sed -i -e 's|http://ports.ubuntu.com|https://ports.ubuntu.com|g' -e 's/^Components:.*/Components: main/' "$root"/etc/apt/sources.list.d/ubuntu.sources
    inside apt-get -o Acquire::Languages=none -o Acquire::https::CaInfo=/tmp/android-ca.pem update
    # The HaiPro Local MCP server needs the full Python standard library.
    inside apt-get -o Acquire::https::CaInfo=/tmp/android-ca.pem install -y --no-install-recommends ca-certificates curl sqlite3 python3
    inside apt-get clean
    exit
fi

if [ "${1:-}" = __serve ]; then
    root=$2
    load_proxy
    sandbox
    run_linux mount -o bind "$base/home" "$root/t3-home"
    printf '%s %s %s\n' "$$" "$(readlink /proc/$$/ns/mnt)" "$(cat /proc/sys/kernel/random/boot_id)" > "$base/instance.new"
    mv "$base/instance.new" "$base/instance"
    exec chroot "$root" /usr/bin/env -i HOME=/t3-home PATH=/usr/local/bin:/usr/bin:/bin LANG=C.UTF-8 \
        HTTP_PROXY="$proxy_http" http_proxy="$proxy_http" \
        HTTPS_PROXY="$proxy_https" https_proxy="$proxy_https" \
        NO_PROXY="$proxy_bypass" no_proxy="$proxy_bypass" \
        /opt/t3/t3 serve --host 127.0.0.1 --port 13774 --no-lan
fi

instance() {
    [ -f "$base/instance" ] &&
        read -r pid namespace boot < "$base/instance" &&
        [ "$boot" = "$(cat /proc/sys/kernel/random/boot_id)" ] &&
        [ "$namespace" != "$(readlink /proc/self/ns/mnt)" ]
}

# Run one program inside the running server's mount namespace and root, with the server's home.
# Arguments stay an argv list end to end; nothing here is evaluated by a shell.
in_server() {
    root=$base/$(cat "$base/current")
    instance && [ "$(readlink "/proc/$pid/ns/mnt" 2>/dev/null)" = "$namespace" ] || die "T3 is not running"
    exec "$root/lib/ld-linux-aarch64.so.1" --library-path "$root/lib/aarch64-linux-gnu" \
        "$root/usr/bin/nsenter" -t "$pid" -m --root --wd="/proc/$pid/root" -- \
        /usr/bin/env -i HOME=/t3-home PATH=/usr/local/bin:/usr/bin:/bin LANG=C.UTF-8 "$@"
}

# The Broker's T3 Engine adapter and the MCP registration run here, without the control lock: they
# only read the instance record, so a long `thread show` poll never blocks start or stop.
case "${1:-}" in
    cli)
        shift
        case "${1:-}" in thread|project) ;; *) die "Usage: $self cli {thread|project} ..." ;; esac
        in_server /opt/t3/t3 "$@" ;;
    mcp-register)
        shift
        in_server /usr/bin/python3 /t3-home/.haipro/mcp/register_mcp.py --home /t3-home \
            --server /t3-home/.haipro/mcp/haipro_local_mcp.py "$@" ;;
esac

exec 9>"$base/control.lock"
flock -x 9 9>&9

members() {
    # procfs PID paths contain no spaces or newlines. Batch symlink reads.
    # shellcheck disable=SC2012
    ls -l /proc/[0-9]*/ns/mnt 2>/dev/null | awk -v namespace="$namespace" '
        $NF == namespace {
            split($(NF-2), path, "/")
            print path[3]
        }'
}

stop() {
    instance || return 0
    if [ "$(readlink "/proc/$pid/ns/mnt" 2>/dev/null)" = "$namespace" ]; then
        kill -TERM "$pid" 2>/dev/null || :
    fi
    for _ in $(seq 1 15); do
        [ ! -e "/proc/$pid/ns/mnt" ] && break
        sleep 1
    done
    for signal in TERM KILL; do
        remaining=$(members)
        if [ -z "$remaining" ]; then
            unlink "$base/instance"
            return
        fi
        for member in $remaining; do
            if [ "$(readlink "/proc/$member/ns/mnt" 2>/dev/null)" = "$namespace" ]; then
                kill "-$signal" "$member" 2>/dev/null || :
            fi
        done
        sleep 1
    done
    [ -z "$(members)" ] || die "T3 mount namespace still has processes"
    unlink "$base/instance"
}

http() {
    inside curl --noproxy '*' --max-time 2 -s -o /dev/null -w '%{http_code}' "$url"
}

ensure_workspace() {
    # T3 resolves a thread's project by ID or by an absolute path registered with the server.
    output=$(in_server /opt/t3/t3 project add "$workspace" 2>&1) && return
    case "$output" in
        *"ProjectAlreadyExistsError: An active project already exists for '$workspace'."*) return 0 ;;
        *) die "Could not register the default T3 project at $workspace" ;;
    esac
}

start() {
    mkdir -p "$root$workspace"
    if instance && [ "$(readlink "/proc/$pid/ns/mnt" 2>/dev/null)" = "$namespace" ]; then
        [ "$(http)" = 200 ] || die "T3 is running but HTTP is unavailable"
        ensure_workspace
        return
    fi
    stop
    if nc -z -w 1 127.0.0.1 13774 >/dev/null 2>&1; then
        die "Port 13774 is already in use"
    fi
    started=$(cut -d' ' -f1 /proc/uptime)
    toybox nohup setsid unshare -m "$self" __serve "$root" 9>&- </dev/null >/dev/null 2>>"$base/server.log" &
    launcher=$!
    for _ in $(seq 1 120); do
        if instance && [ "$(readlink "/proc/$pid/ns/mnt" 2>/dev/null)" = "$namespace" ] && [ "$(http)" = 200 ]; then
            if ! (ensure_workspace); then
                stop
                die "T3 startup could not register the default project"
            fi
            awk -v start="$started" '{printf "HTTP 200 in %.2f s\n", $1-start}' /proc/uptime
            return
        fi
        kill -0 "$launcher" 2>/dev/null || break
        sleep 0.25
    done
    kill -TERM "$launcher" 2>/dev/null || :
    wait "$launcher" 2>/dev/null || :
    stop
    die "T3 startup failed. Inspect $base/server.log"
}

case "${1:-}" in
    stop) stop; exit ;;
    __activate)
        stage=$2 release=$3
        if [ -f "$base/current" ] && [ "$(cat "$base/current")" != "$release" ]; then
            stop
        fi
        mv "$stage/t3-engine-ctl.sh" "$self"
        printf '%s\n' "$release" > "$base/current.new"
        mv "$base/current.new" "$base/current"
        exit ;;
    *) root=$base/$(cat "$base/current") ;;
esac
case "${1:-}" in
    start) start ;;
    restart) stop; start ;;
    status|health)
        if instance && [ "$(readlink "/proc/$pid/ns/mnt" 2>/dev/null)" = "$namespace" ]; then
            code=$(http || :)
            printf 'PID=%s HTTP=%s\n' "$pid" "$code"
            awk '/^VmRSS:/ {print}' "/proc/$pid/status"
        else
            echo "stopped"
            code=000
        fi
        awk '/^MemAvailable:/ {print}' /proc/meminfo
        if [ "$1" = health ]; then
            [ "$code" = 200 ] || die "T3 HTTP is unavailable"
            result=$(run_linux nsenter -t "$pid" -m --root --wd="/proc/$pid/root" -- \
                /usr/bin/sqlite3 -readonly -cmd '.timeout 3000' \
                /t3-home/.t3/userdata/statev2.sqlite 'PRAGMA integrity_check;')
            printf 'statev2.sqlite: %s\n' "$result"
            [ "$result" = ok ]
        fi ;;
    *) die "Usage: $self {start|stop|restart|status|health|cli|mcp-register}" ;;
esac
