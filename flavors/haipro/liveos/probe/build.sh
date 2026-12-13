#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Build the offline development probe from the installed host's exact Hermes libraries.
set -euo pipefail
source_dir="$(cd "$(dirname "$0")" && pwd)"
source "$source_dir/../../../../scripts/android-env.sh"
if [[ $# != 2 ]]; then echo "usage: $0 TakuAgent.apk new-output-directory" >&2; exit 2; fi
umask 077
app="$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"
mkdir "$2"
cd "$2"
N="$SDK/ndk/28.0.13004108/toolchains/llvm/prebuilt/darwin-x86_64/bin"
cache="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
python3 - "$cache" "$app" <<'PY'
from pathlib import Path
import sys, zipfile, hashlib

def require(value, message):
    if not value:
        raise SystemExit(message)

def headers(package, module, digest):
    candidates = list((Path(sys.argv[1])/package).glob('*/*-release.aar'))
    matches = [p for p in candidates if hashlib.sha256(p.read_bytes()).hexdigest() == digest]
    require(matches, 'Missing pinned header archive for ' + package)
    with zipfile.ZipFile(matches[0]) as z:
        for path in z.namelist():
            if path.startswith('prefab/modules/'+module+'/include/'):
                z.extract(path)

headers('com.facebook.hermes/hermes-android/260318099.0.5','hermesvm',
        '1c171d2ace4057127a91ee543c3fd17206fce5053c2ea85aa9376473f1e200eb')
headers('com.facebook.react/react-android/0.88.1','jsi',
        '74db2cd99de245e56b2779b581fc4586fef2fd630ce5940cacfe7eb8cfd42b2c')

def dependency(package, pattern, digest):
    for entry in (Path(sys.argv[1])/package).glob(pattern):
        if hashlib.sha256(entry.read_bytes()).hexdigest() == digest:
            return entry
    raise SystemExit('Missing dependency for ' + package)

fbjni = dependency('com.facebook.fbjni/fbjni/0.7.0','*/*.aar',
                   '7e319ae110ac5e5ef18904170aea5c3e753e915d196699d7fd39d36c8e1dfe36')
with zipfile.ZipFile(fbjni) as aar:
    Path('fbjni.jar').write_bytes(aar.read('classes.jar'))
loader = dependency('com.facebook.soloader/nativeloader/0.12.1','*/*.jar',
                    '971ded86009c0ac56fb2275e128f852e7dcbc41a40cd799688f8a1aebde5195d')
Path('loader.jar').write_bytes(loader.read_bytes())
with zipfile.ZipFile(sys.argv[2]) as apk:
    for name,digest in {
        'hermesvm':'692e6644a32faead01e1a06b8b95d49b1c77c0b7e687e8cf09c26f46ff8bf55d',
        'jsi':'3dbec7cab217091260fff92c2bfd712f71265e7ba9cb2359c939fdaf999dc325',
        'c++_shared':'3e852764502d06e0cf1080d532ae7c608b7649d946a3a9d7e84e3d4b7d683214',
        'fbjni':'a9e35ba55d3f956920281f519385f8a72475ee24819799cb08375fdd4cce2b22',
    }.items():
        path = Path('lib/arm64-v8a/lib' + name + '.so')
        content = apk.read(str(path))
        require(hashlib.sha256(content).hexdigest() == digest, 'Unrecognized ' + name)
        path.parent.mkdir(exist_ok=True,parents=True)
        path.write_bytes(content)
PY
"$N"/aarch64-linux-android35-clang++ -std=c++20 -O2 -Wall -Werror -fvisibility=hidden -fPIC -shared -isystem prefab/modules/hermesvm/include -isystem prefab/modules/jsi/include "$source_dir/liveprobe.cpp" -Llib/arm64-v8a -lhermesvm -ljsi -Wl,-z,defs,-z,max-page-size=16384 -o lib/arm64-v8a/libliveprobe.so
mkdir classes dex
"$JDK/bin/javac" --release 17 -Xlint:all -Werror -classpath "$ANDROID_JAR:loader.jar" -d classes "$source_dir"/src/*.java
"$JDK/bin/jar" --create --file classes.jar -C classes .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output dex classes.jar fbjni.jar loader.jar
"$TOOLS/aapt2" link -o unsigned.apk -I "$ANDROID_JAR" --manifest "$source_dir/AndroidManifest.xml"
(cd dex && zip -q ../unsigned.apk classes.dex)
zip -q unsigned.apk lib/arm64-v8a/*.so
"$TOOLS/zipalign" -f 4 unsigned.apk aligned.apk
# A disposable local signing identity. No platform certificate or account is used.
tmp="$(mktemp -d)"
trap 'rm -f "$tmp/dev.p12"; rmdir "$tmp"' EXIT
"$JDK/bin/keytool" -genkeypair -alias probe -keystore "$tmp/dev.p12" -storetype PKCS12 -storepass development -keyalg RSA -keysize 2048 -dname CN=LiveOSProbe -validity 30
"$TOOLS/apksigner" sign --ks "$tmp/dev.p12" --ks-pass pass:development --out LiveProbe.apk aligned.apk
"$TOOLS/apksigner" verify LiveProbe.apk
shasum -a 256 LiveProbe.apk lib/arm64-v8a/*.so > artifacts.sha256
cat artifacts.sha256
