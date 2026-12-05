#!/usr/bin/env bash
# 2026-10-12 (improvement I7.1) - reproducible cold-start measurement (adb, no gradle).
# Usage: tools/startup_bench.sh [-n iterations] [--package pkg] [--activity act] [--serial s]
# Skips cleanly (exit 0) when no ready device/emulator is attached.
TMPDIR="${TMPDIR:-$PWD}"   # deep-10 D10-M2 - use it before it is set
set -euo pipefail
cd "$(dirname "$0")/.."

SDK="${ANDROID_HOME:-${LOCALAPPDATA:-$HOME/AppData/Local}/Android/Sdk}"
ADB="${ADB:-}"
if [ -z "$ADB" ]; then
    if [ -x "$SDK/platform-tools/adb.exe" ]; then
        ADB="$SDK/platform-tools/adb.exe"
    else
        ADB="adb"
    fi
fi

PKG="excp.rikkahub"
ACT="me.rerere.rikkahub.RouteActivity"
N=5
SERIAL="${ANDROID_SERIAL:-}"

while [ $# -gt 0 ]; do
    case "$1" in
        -n)
            N="$2"
            shift 2
            ;;
        --package)
            PKG="$2"
            shift 2
            ;;
        --activity)
            ACT="$2"
            shift 2
            ;;
        --serial)
            SERIAL="$2"
            shift 2
            ;;
        *)
            echo "startup_bench: unknown argument: $1" >&2
            exit 2
            ;;
    esac
done

if [ -z "$SERIAL" ]; then
    SERIAL="$("$ADB" devices 2>/dev/null | awk '$2=="device" {print $1; exit}' || true)"
fi
if [ -z "$SERIAL" ]; then
    echo "startup_bench: [skip] no ready device attached"
    exit 0
fi

echo "startup_bench: $PKG cold starts on $SERIAL (N=$N)"
COLLECTED=0
: > "$TMPDIR/startup_times.txt"
for i in $(seq 1 "$N"); do
    "$ADB" -s "$SERIAL" shell am force-stop "$PKG" >/dev/null 2>&1 || true
    sleep 1
    t="$("$ADB" -s "$SERIAL" shell am start -W -n "$PKG/$ACT" 2>/dev/null | awk -F': ' '/TotalTime/ {print $2}' | tr -d '[:space:]')"
    if [ -n "$t" ]; then
        echo "  run $i: ${t} ms"
        echo "$t" >> "$TMPDIR/startup_times.txt"
        COLLECTED=$((COLLECTED + 1))
    fi
    sleep 1
done

if [ "$COLLECTED" -eq 0 ]; then
    echo "startup_bench: no measurements captured (is the app installed on $SERIAL?)"
    exit 1
fi

sort -n "$TMPDIR/startup_times.txt" > "$TMPDIR/startup_times_sorted.txt"
MIN="$(head -1 "$TMPDIR/startup_times_sorted.txt")"
MAX="$(tail -1 "$TMPDIR/startup_times_sorted.txt")"
MID=$((COLLECTED / 2))
if [ $((COLLECTED % 2)) -eq 1 ]; then
    MEDIAN="$(sed -n "$((MID + 1))p" "$TMPDIR/startup_times_sorted.txt")"
else
    A="$(sed -n "${MID}p" "$TMPDIR/startup_times_sorted.txt")"
    B="$(sed -n "$((MID + 1))p" "$TMPDIR/startup_times_sorted.txt")"
    MEDIAN=$(((A + B) / 2))
fi

echo "startup_bench: min=$MIN ms  median=$MEDIAN ms  max=$MAX ms  (n=$COLLECTED, $SERIAL)"
