#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

usage() {
    cat <<'HELP'
Usage: hotpush-wifi.sh [--target SERIAL|HOST:PORT] [--dry-run] [--skip-smoke]
                       [--broker JAR] [--assistant-apk APK] [--agent-apk APK]
       hotpush-wifi.sh --pair HOST:PORT [--dry-run]

Explicit artifact flags select only those artifacts. With no artifact flags,
use whichever standard outputs exist in the checkout:
  system/assistant/out/task-broker.jar
  system/assistant/out/AgentOSAssistant.apk
  system/agent-app/out/TakuAgent.apk

If multiple devices are found, pass --target. For first-time TLS pairing,
open Wireless debugging > Pair device with pairing code and use --pair
with the pairing port. Use the separate debugging port for --target.
Requires Android platform-tools (adb on PATH, or set ADB).
HELP
}

die() { printf '%s\n' "$*" >&2; exit 1; }
adb_bin=${ADB:-adb}
target= pair= broker= assistant= agent= dry_run=0 skip_smoke=0
while (($#)); do
    case "$1" in
        --help|-h) usage; exit 0 ;;
        --dry-run) dry_run=1; shift ;;
        --skip-smoke) skip_smoke=1; shift ;;
        --target|--pair|--broker|--assistant-apk|--agent-apk)
            (($# >= 2)) && [[ -n $2 && $2 != --* ]] || die "Missing value for $1"
            case "$1" in
                --target) target=$2 ;;
                --pair) pair=$2 ;;
                --broker) broker=$2 ;;
                --assistant-apk) assistant=$2 ;;
                --agent-apk) agent=$2 ;;
            esac
            shift 2 ;;
        *) die "Unknown option: $1" ;;
    esac
done

is_endpoint() {
    [[ $1 =~ ^([[:alnum:]_.-]+|\[[[:alnum:]:.%_-]+\]):([0-9]{1,5})$ ]] &&
        ((10#${BASH_REMATCH[2]} >= 1 && 10#${BASH_REMATCH[2]} <= 65535))
}

follow_endpoint() {
    local host=${endpoint%:*} found
    found=$("$adb_bin" mdns services 2>/dev/null | awk -v host="$host" '
        $2 == "_adb-tls-connect._tcp" { e = $3; sub(/:[0-9]+$/, "", e); if (e == host) { print $3; exit } }')
    if [[ -n $found && $found != "$endpoint" ]] && is_endpoint "$found"; then
        printf 'TLS debugging port moved: %s -> %s\n' "$endpoint" "$found"
        "$adb_bin" disconnect "$endpoint" >/dev/null 2>&1 || true
        endpoint=$found
        target=$found
        device=("$adb_bin" -s "$target")
    fi
}

command -v "$adb_bin" >/dev/null || die 'adb is required.'
if [[ -n $pair ]]; then
    is_endpoint "$pair" || die 'Expected --pair HOST:PORT.'
    [[ -z $target$broker$assistant$agent && $skip_smoke == 0 ]] ||
        die 'Use --pair as a separate command.'
    printf 'Pairing endpoint: %s\n' "$pair"
    if ((dry_run)); then
        printf 'Would run adb pair and prompt for the pairing code.\n'
        exit 0
    fi
    printf 'Enter the pairing code shown on the device when adb prompts.\n'
    exec "$adb_bin" pair "$pair"
fi

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
if [[ -z $broker$assistant$agent ]]; then
    [[ ! -f $root/system/assistant/out/task-broker.jar ]] || broker=$root/system/assistant/out/task-broker.jar
    [[ ! -f $root/system/assistant/out/AgentOSAssistant.apk ]] || assistant=$root/system/assistant/out/AgentOSAssistant.apk
    [[ ! -f $root/system/agent-app/out/TakuAgent.apk ]] || agent=$root/system/agent-app/out/TakuAgent.apk
fi
for artifact in "$broker" "$assistant" "$agent"; do
    [[ -z $artifact || ( -f $artifact && -r $artifact && -s $artifact ) ]] ||
        die "Missing, unreadable or empty artifact: $artifact"
done
# Absolute paths keep filenames starting with '-' out of adb's option parser.
[[ -z $broker || $broker = /* ]] || broker=$PWD/$broker
[[ -z $assistant || $assistant = /* ]] || assistant=$PWD/$assistant
[[ -z $agent || $agent = /* ]] || agent=$PWD/$agent

devices=$("$adb_bin" devices)
connected=$(awk '$2 == "device" { print $1 }' <<< "$devices")
endpoint=
if [[ -z $target ]]; then
    if [[ -n $connected ]]; then
        printf 'Connected devices:\n%s\n' "$connected"
        [[ $connected != *$'\n'* ]] || die 'Multiple devices connected. Choose one with --target.'
        target=$connected
    else
        services=$("$adb_bin" mdns services)
        endpoints=$(awk '$2 == "_adb-tls-connect._tcp" { print $3 }' <<< "$services" | sort -u)
        [[ -n $endpoints ]] || die 'No connected device or TLS debugging service found. Use --pair or --target.'
        printf 'TLS debugging endpoints:\n%s\n' "$endpoints"
        [[ $endpoints != *$'\n'* ]] || die 'Multiple TLS endpoints found. Choose one with --target.'
        is_endpoint "$endpoints" || die 'Invalid mDNS debugging endpoint.'
        target=$endpoints
    fi
fi
if is_endpoint "$target"; then endpoint=$target; fi
online=0
if [[ $'\n'$connected$'\n' == *$'\n'"$target"$'\n'* ]]; then online=1; fi
if (( ! online )) && [[ -z $endpoint ]]; then
    die 'The requested serial is not connected as an ADB device.'
fi

printf 'Target: %s\n' "$target"
if ((dry_run)); then
    ((online)) || printf 'Would connect to %s.\n' "$endpoint"
    printf 'Would verify ro.build.type=userdebug.\n'
    [[ -z $broker ]] || printf 'Would root and remount, back up Broker, atomically replace it with %s, and restart taku_broker.\n' "$broker"
    [[ -z $assistant ]] || printf 'Would run adb install -r --no-incremental %s.\n' "$assistant"
    [[ -z $agent ]] || printf 'Would run adb install -r --no-incremental %s.\n' "$agent"
    [[ -n $broker$assistant$agent ]] || printf 'No artifacts found. Build them or specify their paths.\n'
    ((skip_smoke)) || printf 'Would check Broker, recent crash logs and default input method.\n'
    exit 0
fi
[[ -n $broker$assistant$agent ]] || die 'No artifacts found. Build them or specify their paths.'
if (( ! online )); then "$adb_bin" connect "$endpoint"; fi
device=("$adb_bin" -s "$target")
[[ $("${device[@]}" get-state) == device ]] || die 'Selected device is unavailable.'
[[ $("${device[@]}" shell getprop ro.build.type) == userdebug ]] ||
    die 'Hot push requires ro.build.type=userdebug.'

if (( ! skip_smoke )); then
    ime_before=$("${device[@]}" shell settings --user current get secure default_input_method)
    log_start=$("${device[@]}" shell "date '+%m-%d %H:%M:%S.000'")
    [[ $log_start =~ ^[0-9]{2}-[0-9]{2}\ [0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{3}$ ]] ||
        die 'Could not determine the device log timestamp.'
fi

if [[ -n $broker ]]; then
    sha=$(git -C "$root" rev-parse --short HEAD)
    # Over Wi-Fi adb root times out waiting for the restarted adbd (new
    # port) and exits 1; the loop below is the real check.
    "${device[@]}" root || true
    rooted=0
    for ((attempt=0; attempt<30; attempt++)); do
        if [[ $("${device[@]}" shell id -u 2>/dev/null) == 0 ]]; then
            rooted=1
            break
        fi
        if [[ -n $endpoint ]]; then
            # adbd restarts on root and Android gives the TLS service a new
            # random port, so follow this host's advertised port via mDNS.
            follow_endpoint
            "$adb_bin" connect "$endpoint" >/dev/null 2>&1 || true
        fi
        sleep 1
    done
    ((rooted)) || die 'Root ADB did not return after restart. Check the selected transport.'
    remount=$("${device[@]}" remount 2>&1) || die "$remount"
    printf '%s\n' "$remount"
    [[ $remount != *[Rr]eboot* && $remount == *[Rr]'emount succeeded'* ]] ||
        die 'Remount did not report writable partitions ready. Resolve the device instructions before retrying.'

    live=/system_ext/framework/agentos-task-broker.jar
    stage=/system_ext/framework/.haipro-hotpush
    "${device[@]}" shell mkdir -m 700 "$stage" ||
        die "Could not reserve $stage. Check for another hot push or an interrupted run."
    cleanup_stage() {
        "${device[@]}" shell "rm -f '$stage/broker.jar' '$stage/context'; rmdir '$stage'" ||
            printf 'Could not clean staging directory %s.\n' "$stage" >&2
    }
    trap cleanup_stage EXIT
    "${device[@]}" shell "sh -s '$live' '$stage' '$sha'" <<'BACKUP'
set -eu
live=$1
stage=$2
umask 077
backup_root=/data/local/tmp/haipro-backup
for directory in "$backup_root" "$backup_root/$3"; do
    mkdir -m 700 "$directory" 2>/dev/null || true
    [ ! -L "$directory" ] &&
        [ "$(stat -c '%u:%a' "$directory")" = 0:700 ] || exit 1
done
backup=$(mktemp -d "$backup_root/$3/broker.XXXXXXXX")
ls -Zd "$live" > "$backup/selinux.txt"
stat -c '%u %g %a' "$live" > "$backup/permissions.txt"
cp -p "$live" "$backup/agentos-task-broker.jar"
read -r context _ < "$backup/selinux.txt"
case "$context" in
    *:*:*:*) printf '%s\n' "$context" > "$stage/context" ;;
    *) exit 1 ;;
esac
printf 'Broker backup: %s\n' "$backup"
BACKUP
    "${device[@]}" push "$broker" "$stage/broker.jar"
    "${device[@]}" shell "sh -s '$live' '$stage'" <<'REPLACE'
set -eu
live=$1
stage=$2
candidate=$stage/broker.jar
read -r context < "$stage/context"
chown 0:0 "$candidate"
chmod 0644 "$candidate"
chcon "$context" "$candidate"
mv -f "$candidate" "$live"
setprop ctl.restart taku_broker
REPLACE
    cleanup_stage
    trap - EXIT
fi

[[ -z $assistant ]] || "${device[@]}" install -r --no-incremental "$assistant"
[[ -z $agent ]] || "${device[@]}" install -r --no-incremental "$agent"

if (( ! skip_smoke )); then
    running=0
    for ((attempt=0; attempt<10; attempt++)); do
        # The Broker shows up as app_process, so pidof cannot find it by class
        # name; read the init service PID's command line instead.
        broker_cmdline=$("${device[@]}" shell 'p=$(getprop init.svc_debug_pid.taku_broker); [ -n "$p" ] && tr "\0" " " < "/proc/$p/cmdline"' 2>/dev/null || true)
        if [[ $("${device[@]}" shell getprop init.svc.taku_broker) == running &&
            $broker_cmdline == *org.agentos.lab.TaskBroker* ]]; then
            running=1
            break
        fi
        sleep 1
    done
    ((running)) || die 'Smoke check failed: Broker is not running.'
    logs=$("${device[@]}" shell "logcat -b main -b system -b crash -d -T '$log_start'")
    # Only crashes of HaiPro processes count: unrelated system apps may be
    # crash-looping on this ROM already.
    crashed=$(awk '
        /NoClassDefFoundError|FATAL EXCEPTION IN SYSTEM PROCESS/ { print; exit }
        /Fatal signal/ && /org\.agentos|org\.taku|app_process|TaskBroker/ { print; exit }
        /FATAL EXCEPTION/ { fatal = 1; next }
        fatal && /Process: / {
            if ($0 ~ /Process: (org\.agentos|org\.taku|app_process|com\.tencent\.wetype)/) { print; exit }
            fatal = 0
        }' <<< "$logs")
    if [[ -n $crashed ]]; then
        die "Smoke check failed: HaiPro crash in device logs since hot push started: $crashed"
    fi
    ime=$("${device[@]}" shell settings --user current get secure default_input_method)
    enabled=$("${device[@]}" shell ime list --user current -s)
    [[ -n $ime && $ime != null && $ime == "$ime_before" &&
        $'\n'$enabled$'\n' == *$'\n'"$ime"$'\n'* ]] ||
        die 'Smoke check failed: default input method changed or is not enabled.'
    printf 'Smoke checks passed.\n'
fi
printf 'Hot push completed.\n'
