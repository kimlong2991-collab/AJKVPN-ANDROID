#!/usr/bin/env bash
# Puts the official eztunnel program (github.com/B3hnamR/EZTunnel, AGPL-3.0, unmodified) into
# app/src/main/jniLibs/arm64-v8a/libeztunnel.so. The app runs it as a program for "EZ Tunnel" servers (core/EzTunnel.java).
# It is a static Linux binary, so it needs nothing from Android. arm64 only: the project makes no 32-bit ARM build.
# Offline / GitHub release gone: put eztunnel-linux-aarch64.tar.gz into third_party/ of this project.
set -euo pipefail
VER=0.17.0
SUM=eeaa2fefd2935d2e8d1411c9135dc3c76ab8562d60763ad2cb47d2e8bd22283a
F=eztunnel-linux-aarch64.tar.gz
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT/app/src/main/jniLibs/arm64-v8a/libeztunnel.so"
ok() { [ -f "$1" ] && echo "$SUM  $1" | sha256sum -c --quiet - 2>/dev/null; }
if ok "$OUT"; then echo "eztunnel $VER is there"; exit 0; fi
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
if [ -f "$ROOT/third_party/$F" ]; then cp "$ROOT/third_party/$F" "$T/$F"
else curl -fsSL --retry 5 --retry-delay 5 -o "$T/$F" "https://github.com/B3hnamR/EZTunnel/releases/download/v$VER/$F"; fi
tar -xzf "$T/$F" -C "$T"
ok "$T/eztunnel-linux/bin/eztunnel" || { echo "eztunnel: wrong checksum, not used"; exit 1; }
mkdir -p "$(dirname "$OUT")"
install -m755 "$T/eztunnel-linux/bin/eztunnel" "$OUT"
# the licence goes into the app too
mkdir -p "$ROOT/app/src/main/assets/licenses"
cp "$T/eztunnel-linux/LICENSE" "$ROOT/app/src/main/assets/licenses/EZTUNNEL-AGPL-3.0.txt"
ls -l "$OUT"
