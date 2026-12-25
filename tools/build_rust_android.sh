#!/usr/bin/env bash
# Builds the Rust libraries into app/src/main/jniLibs/<abi>/:
#   libajaktun.so (rust/ajaktun)  the TUN engine: raw IP packets of the VPN interface <-> the app
#   libajkcore.so (rust/ajkcore)  the older engine, used when the first one does not start
#
#   With the Android NDK (CI, a PC):  ANDROID_NDK_HOME=/path/to/ndk tools/build_rust_android.sh
#       -> arm64-v8a, armeabi-v7a, x86_64, x86   (every phone, tablet, Chromebook and emulator, Android 5.0+)
#   In Termux on the phone itself:     pkg install rust && tools/build_rust_android.sh
#       -> arm64-v8a only (the phone's own architecture), enough to test on that phone
#
# ABIS="arm64-v8a armeabi-v7a" limits the list.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CRATES="ajaktun ajkcore"
OUT="$ROOT/app/src/main/jniLibs"
API=21                                   # minSdk
# 16 KB page alignment: required by Android 15+ devices that use 16 KB memory pages
PAGE="-C link-arg=-Wl,-z,max-page-size=16384 -C link-arg=-Wl,-z,common-page-size=16384"

abi_target() {
  case "$1" in
    arm64-v8a) echo aarch64-linux-android ;;
    armeabi-v7a) echo armv7-linux-androideabi ;;
    x86_64) echo x86_64-linux-android ;;
    x86) echo i686-linux-android ;;
    *) echo "unknown ABI $1" >&2; exit 1 ;;
  esac
}
abi_clang() {
  case "$1" in
    arm64-v8a) echo aarch64-linux-android$API-clang ;;
    armeabi-v7a) echo armv7a-linux-androideabi$API-clang ;;
    x86_64) echo x86_64-linux-android$API-clang ;;
    x86) echo i686-linux-android$API-clang ;;
  esac
}

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_ROOT:-}}}"

if [ -z "$NDK" ] && uname -o 2>/dev/null | grep -qi android; then
  # Termux: the host is aarch64-linux-android already
  echo ">> Termux build (arm64-v8a)"
  mkdir -p "$OUT/arm64-v8a"
  for c in $CRATES; do
    (cd "$ROOT/rust/$c" && RUSTFLAGS="$PAGE" cargo build --release)
    cp "$ROOT/rust/$c/target/release/lib$c.so" "$OUT/arm64-v8a/lib$c.so"
  done
  ls -l "$OUT"/*/lib*.so
  exit 0
fi

[ -n "$NDK" ] || { echo "Set ANDROID_NDK_HOME (or run in Termux with: pkg install rust)" >&2; exit 1; }
HOST_TAG=linux-x86_64
[ "$(uname -s)" = Darwin ] && HOST_TAG=darwin-x86_64
BIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
[ -d "$BIN" ] || { echo "NDK toolchain not found in $BIN" >&2; exit 1; }

for abi in ${ABIS:-arm64-v8a armeabi-v7a x86_64 x86}; do
  t=$(abi_target "$abi")
  rustup target add "$t" >/dev/null 2>&1 || true
  up=$(echo "$t" | tr 'a-z-' 'A-Z_')
  export "CARGO_TARGET_${up}_LINKER=$BIN/$(abi_clang "$abi")"
  export "CARGO_TARGET_${up}_RUSTFLAGS=$PAGE"
  echo ">> $abi ($t)"
  mkdir -p "$OUT/$abi"
  for c in $CRATES; do
    (cd "$ROOT/rust/$c" && cargo build --release --target "$t")
    cp "$ROOT/rust/$c/target/$t/release/lib$c.so" "$OUT/$abi/lib$c.so"
  done
done
ls -l "$OUT"/*/lib*.so
