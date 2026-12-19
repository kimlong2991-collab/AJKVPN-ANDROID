#!/usr/bin/env bash
# Builds hev-socks5-tunnel (heiher/hev-socks5-tunnel, MIT) into app/src/main/jniLibs/<abi>/libhev-socks5-tunnel.so
# for every ABI, with its JNI functions on com.ajkvpn.kh.core.HevTunnel.
#   ANDROID_NDK_HOME=/path/to/ndk tools/build_hev_android.sh
# The source is fetched WITH its git submodules (hev-task-system, lwip, yaml, core): a GitHub "Download ZIP" has
# them empty and cannot be built. HEV_REF picks a branch / tag (default: main).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/app/src/main/jniLibs"
WORK="${HEV_WORK:-$ROOT/build/hev-socks5-tunnel}"
REF="${HEV_REF:-main}"
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_ROOT:-}}}"
[ -n "$NDK" ] || { echo "Set ANDROID_NDK_HOME"; exit 1; }

if [ ! -f "$WORK/third-part/lwip/Android.mk" ]; then
  rm -rf "$WORK"
  git clone --depth 1 --branch "$REF" --recurse-submodules --shallow-submodules \
    https://github.com/heiher/hev-socks5-tunnel "$WORK"
fi
cd "$WORK"
echo "hev-socks5-tunnel $(git rev-parse --short HEAD)"

build() {   # $1 = APP_PLATFORM
  rm -rf libs obj
  "$NDK/ndk-build" -j"$(nproc)" NDK_PROJECT_PATH=. APP_BUILD_SCRIPT=./Android.mk NDK_APPLICATION_MK=./Application.mk \
    APP_PLATFORM="$1" APP_ABI="arm64-v8a armeabi-v7a x86_64 x86" \
    "APP_CFLAGS=-O3 -DPKGNAME=com/ajkvpn/kh/core -DCLSNAME=HevTunnel" hev-socks5-tunnel
}
# the app runs from Android 5.0 (API 21): build for it; if hev needs newer APIs, API 29 (older phones then use the
# app's built-in engine automatically)
if build android-21; then
  echo "built for API 21"
else
  echo "!! API 21 build failed, building for API 29 (Android 10+ use hev, older phones the built-in engine)"
  build android-29
fi
# with a module name as goal, ndk-build leaves the library in obj/local/<abi>/ (not stripped) instead of libs/<abi>/
STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
for abi in arm64-v8a armeabi-v7a x86_64 x86; do
  mkdir -p "$OUT/$abi"
  if [ -f "libs/$abi/libhev-socks5-tunnel.so" ]; then
    cp "libs/$abi/libhev-socks5-tunnel.so" "$OUT/$abi/"
  elif [ -f "obj/local/$abi/libhev-socks5-tunnel.so" ]; then
    cp "obj/local/$abi/libhev-socks5-tunnel.so" "$OUT/$abi/"
    "$STRIP" --strip-unneeded "$OUT/$abi/libhev-socks5-tunnel.so"
  else
    echo "!! libhev-socks5-tunnel.so for $abi not found:"; find libs obj -name "libhev-socks5-tunnel.so" 2>/dev/null; exit 1
  fi
done
ls -la "$OUT"/*/libhev-socks5-tunnel.so
