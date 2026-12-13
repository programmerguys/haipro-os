#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# No adb, models or model credentials. Only fetch the pinned upstream source when absent.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../../.." && pwd)"
out="$root/out/dev2/inference"
target="${1:-android}"
case "$target" in
  android|fast|host) ;;
  *) echo 'Usage: build.sh [android|fast|host]' >&2; exit 2 ;;
esac
commit=1579b02545274244eb159d204218d8dfab37baf0
digest=4dbb399c78926173db017bf6305c2293193d6701def327ecb886790ec8016862
url="https://codeload.github.com/ggml-org/llama.cpp/tar.gz/$commit"
mkdir -p "$out/$target"
cache="$out/llama.tar.gz"
work="$(mktemp -d "$out/$target/work.XXXXXXXX")"
trap 'python3 -c "import shutil,sys; shutil.rmtree(sys.argv[1])" "$work"' EXIT
verify() { printf '%s  %s\n' "$digest" "$1" | shasum -a 256 -c -; }
if [[ ! -f "$cache" ]]; then
  curl -q --proto '=https' --proto-redir '=https' --fail --location --retry 2 --max-time 300 "$url" -o "$work/source.tgz"
  verify "$work/source.tgz"
  mv "$work/source.tgz" "$cache"
fi
verify "$cache"
mkdir "$work/source"
tar -xzf "$cache" --strip-components=1 -C "$work/source"
flags=(-DCMAKE_BUILD_TYPE=Release)
if [[ "$target" != host ]]; then
  ndk="${ANDROID_NDK:-${ANDROID_HOME:-$HOME/Library/Android/sdk}/ndk/28.0.13004108}"
  flags+=("-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake"
          -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28
          -DANDROID_STL=c++_static -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON)
fi
if [[ "$target" == fast ]]; then
  # Only the CPU backend uses the raised ISA. No requirement for i8mm, SVE or SME.
  flags+=("-DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16" -DLIVEOS_DOTPROD=ON)
fi
cmake -S "$here" -B "$work/obj" -G Ninja \
  -DLLAMA_CPP_DIR="$work/source" -DLLAMA_BUILD_COMMIT="$commit" "${flags[@]}"
cmake --build "$work/obj" --target liveos-infer --config Release --parallel "${JOBS:-6}"
if [[ "$target" != host ]]; then
  tools=("$ndk"/toolchains/llvm/prebuilt/*/bin/llvm-strip)
  bin="$(dirname "${tools[0]}")"
  "$bin/llvm-strip" --strip-unneeded "$work/obj/liveos-infer" -o "$work/liveos-infer"
  "$bin/llvm-readelf" -d "$work/liveos-infer" | grep NEEDED
else
  cp "$work/obj/liveos-infer" "$work/liveos-infer"
fi
dest="$out/$target"
cp "$work/source/LICENSE" "$dest/LICENSE.llama.cpp"
cp "$work/source/licenses/LICENSE-jsonhpp" "$dest/LICENSE.jsonhpp"
{
  echo "$url"
  echo "sha256 $digest"
  echo "target $target"
  if [[ "$target" == fast ]]; then echo "requires armv8.2-a+dotprod+fp16 (asimddp fphp asimdhp)"; fi
  cmake --version | head -1
  ninja --version
  if [[ "$target" != host ]]; then
    grep '^Pkg.Revision' "$ndk/source.properties"
  fi
} >"$dest/BUILD.txt"
mv "$work/liveos-infer" "$dest/liveos-infer"
(cd "$dest" && shasum -a 256 liveos-infer LICENSE.llama.cpp LICENSE.jsonhpp BUILD.txt >SHA256SUMS && cat SHA256SUMS)
