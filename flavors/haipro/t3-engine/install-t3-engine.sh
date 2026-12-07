#!/usr/bin/env bash
set -euo pipefail
serial=${1:?Usage: install-t3-engine.sh ADB_SERIAL}
adb=(adb -s "$serial")
base=/data/local/agentos/t3-engine
ubuntu='ubuntu-base-24.04.5-base-arm64.tar.gz'
t3='t3-0.1.14-linux-arm64.tar.gz'
release='ubuntu-24.04.5-t3-0.1.14'
dir=$(cd "$(dirname "$0")" && pwd)
scratch=$(mktemp -d)
trap 'python3 -c "import shutil, sys; shutil.rmtree(sys.argv[1])" "$scratch"' EXIT

[[ $("${adb[@]}" shell id -u) == 0 ]] || { echo 'Root ADB required' >&2; exit 1; }
[[ $("${adb[@]}" shell uname -m) == aarch64 ]] || { echo 'ARM64 required' >&2; exit 1; }
curl -fsSL --retry 2 "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/$ubuntu" -o "$scratch/ubuntu.tar.gz"
curl -fsSL --retry 2 "https://github.com/pingdotgg/t3code/releases/download/v0.1.14/$t3" -o "$scratch/t3.tar.gz"
(
    cd "$scratch"
    shasum -a 256 -c <<'SUMS'
a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2  ubuntu.tar.gz
33044030a98677fd09fc47eb2ad01eea166c53416be25fe46269c97fe27c82af  t3.tar.gz
SUMS
)
stage=$("${adb[@]}" shell "umask 077; mkdir -p '$base'; mktemp -d '$base/stage.XXXXXXXX'")
"${adb[@]}" push "$dir/t3-engine-ctl.sh" "$dir/mcp/haipro_local_mcp.py" "$dir/mcp/register_mcp.py" \
    "$scratch/ubuntu.tar.gz" "$scratch/t3.tar.gz" "$stage/"
"${adb[@]}" shell "sh -s -- '$base' '$stage' '$release'" <<'PHONE'
set -eu
umask 077
base=$1 stage=$2 release=$3
exec 9>"$base/install.lock"
flock -x 9 9>&9
chmod 700 "$stage/t3-engine-ctl.sh"
mkdir -p "$base/home"
if [ ! -d "$base/$release" ]; then
    root=$stage/root
    mkdir "$root"
    chmod 755 "$root"
    tar -xzf "$stage/ubuntu.tar.gz" -C "$root"
    mkdir -p "$root/opt/t3" "$root/t3-home"
    tar -xzf "$stage/t3.tar.gz" --strip-components 1 -C "$root/opt/t3"
    unshare -m "$stage/t3-engine-ctl.sh" __bootstrap "$root"
    mv "$root" "$base/$release"
elif [ "$(chroot "$base/$release" /usr/bin/dpkg-query -W -f='${Status}' python3 2>/dev/null)" != 'install ok installed' ]; then
    # Upgrade existing roots that have no interpreter or only python3-minimal.
    unshare -m "$stage/t3-engine-ctl.sh" __bootstrap "$base/$release"
fi
# The HaiPro Local MCP server lives in the T3 home, so it survives version changes (/t3-home/.haipro/mcp).
mkdir -p "$base/home/.haipro/mcp"
mv "$stage/haipro_local_mcp.py" "$stage/register_mcp.py" "$base/home/.haipro/mcp/"
"$stage/t3-engine-ctl.sh" __activate "$stage" "$release"
unlink "$stage/ubuntu.tar.gz"
unlink "$stage/t3.tar.gz"
rmdir "$stage"
PHONE
