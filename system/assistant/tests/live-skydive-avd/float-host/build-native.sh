#!/bin/bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
out="$(dirname "${STAGE_BUILD_DIR:-$HOME/haipro-os/out/live-onboard-qa/cerebras-live/warm/skydive-loop/float-qa/note-fix/build}")"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
cache="$HOME/.gradle/caches/modules-2/files-2.1"
ndk="$sdk/ndk/28.0.13004108/toolchains/llvm/prebuilt/darwin-x86_64/bin"
rn=("$cache"/com.facebook.react/react-android/0.88.1/*/*-release.aar)
fb=("$cache"/com.facebook.fbjni/fbjni/0.7.0/*/*.aar)
mkdir -p "$out/native" "$out/jni/arm64-v8a"
for aar in "${rn[0]}" "${fb[0]}"; do
 unzip -oq "$aar" 'prefab/modules/*/include/*' 'jni/arm64-v8a/*.so' -d "$out/native"
done
headers=()
for inc in "$out"/native/prefab/modules/*/include;do headers+=("-I$inc");done
"$ndk/aarch64-linux-android31-clang++" -std=c++20 -shared -fPIC -Wno-nonportable-include-path -O2 -fexceptions -frtti \
  -DFOLLY_NO_CONFIG=1 -DFOLLY_HAVE_CLOCK_GETTIME=1 -DFOLLY_USE_LIBCPP=1 -DFOLLY_CFG_NO_COROUTINES=1 \
  -DFOLLY_MOBILE=1 -DFOLLY_HAVE_PTHREAD=1 -DFOLLY_HAVE_XSI_STRERROR_R=1 \
  -Wl,--no-undefined,-z,max-page-size=16384,-soname,libappmodules.so -s \
  "${headers[@]}" ../pixel-host/src/main/jni/OnLoad.cpp -L"$out/native/jni/arm64-v8a" -lreactnative -lfbjni -llog -landroid -lc++_shared \
  -o "$out/jni/arm64-v8a/libappmodules.so"
