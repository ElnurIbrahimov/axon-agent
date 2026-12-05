#!/usr/bin/env bash
# Builds axon-bridge (tools/axon-bridge/axon_bridge.c), Axon's helper inside Termux, for the APK:
# static (it runs in Termux's environment, not Axon's), stripped, arm64-v8a and x86_64, into
# workspace/src/main/jniLibs/<abi>/libaxonbridge.so. The APK extracts lib*.so files to the app's
# native library folder, which is where Axon reads the bytes it installs into Termux.
#
# Re-run after any change to axon_bridge.c or vectors.inc; AxonBridgeBinaryTest fails until the
# committed binaries match the sources (SOURCES.sha256).
set -euo pipefail
cd "$(dirname "$0")/.."

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-${LOCALAPPDATA:-}/Android/Sdk}}"
NDK="$(ls -d "$SDK"/ndk/* | sort -V | tail -1)"
HOSTDIR="$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)"
BIN="$NDK/toolchains/llvm/prebuilt/$HOSTDIR/bin"
CC="$BIN/clang"; [ -x "$CC.exe" ] && CC="$CC.exe"
STRIP="$BIN/llvm-strip"; [ -x "$STRIP.exe" ] && STRIP="$STRIP.exe"

SRC=tools/axon-bridge/axon_bridge.c
FLAGS=(-std=c99 -O2 -static -Wall -Wextra -Werror -D_FORTIFY_SOURCE=2 -fstack-protector-strong)

for pair in "arm64-v8a aarch64" "x86_64 x86_64"; do
  set -- $pair
  out="workspace/src/main/jniLibs/$1/libaxonbridge.so"
  mkdir -p "$(dirname "$out")"
  "$CC" --target="$2-linux-android26" "${FLAGS[@]}" -o "$out" "$SRC"
  "$STRIP" "$out"
  echo "built $out ($(wc -c < "$out") bytes)"
done

# Hashed with line endings normalised, so a CRLF checkout matches.
for f in axon_bridge.c vectors.inc; do
  echo "$(tr -d '\r' < "tools/axon-bridge/$f" | sha256sum | cut -c1-64)  $f"
done > tools/axon-bridge/SOURCES.sha256
echo "wrote tools/axon-bridge/SOURCES.sha256"
