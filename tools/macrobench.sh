#!/usr/bin/env bash
# dig 10 F-11 - one-command macrobenchmark runner: builds the :benchmark module, runs the
# StartupBenchmark suite on the attached device/emulator, and prints the extracted metrics.
# Skips cleanly (exit 0) when no ready device exists; exits 1 on real test failures.
#
# Usage: tools/macrobench.sh [--boot <avd-name>] [--class <fqcn>] [--variant release]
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

BOOT_AVD=""
CLASS="me.rerere.rikkahub.benchmark.StartupBenchmark"
VARIANT="benchmark"

while [ $# -gt 0 ]; do
    case "$1" in
        --boot) BOOT_AVD="${2:-}"; shift 2 ;;
        --class) CLASS="${2:-}"; shift 2 ;;
        --variant) VARIANT="${2:-}"; shift 2 ;;
        *) echo "macrobench.sh: unknown argument: $1" >&2; exit 2 ;;
    esac
done

if [ -n "$BOOT_AVD" ]; then
    echo "macrobench: starting emulator @$BOOT_AVD (headless)..."
    "$SDK/emulator/emulator" "@$BOOT_AVD" -no-window -no-audio -no-boot-anim -no-snapshot \
        -gpu swiftshader_indirect >/dev/null 2>&1 &
fi

if [ -n "$BOOT_AVD" ]; then ATTEMPTS=60; else ATTEMPTS=2; fi
SERIAL=""
# Emulators only. The benchmark build now installs as its own package, excp.rikkahub.benchmark,
# so a run no longer replaces (and then uninstalls) the owner's daily app; it still installs and
# uninstalls APKs and seeds settings on whatever device it gets, so a real phone is never picked,
# even when it is the only device.
first_emulator() {
    for s in $("$ADB" devices 2>/dev/null | awk '$2=="device" {print $1}'); do
        case "$s" in emulator-*) echo "$s"; return ;; esac
        if [ "$("$ADB" -s "$s" shell getprop ro.kernel.qemu 2>/dev/null | tr -d '[:space:]')" = "1" ] ||
            [ "$("$ADB" -s "$s" shell getprop ro.boot.qemu 2>/dev/null | tr -d '[:space:]')" = "1" ]; then
            echo "$s"; return
        fi
    done
}
for _ in $(seq 1 "$ATTEMPTS"); do
    SERIAL="$(first_emulator || true)"
    if [ -n "$SERIAL" ] && [ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '[:space:]')" = "1" ]; then
        break
    fi
    SERIAL=""
    sleep 5
done
if [ -z "$SERIAL" ]; then
    echo "macrobench: [skip] no ready emulator attached (real phones are never used) - benchmark not run"
    exit 0
fi

# TMPDIR is unset on most Linux hosts, and under `set -u` a bare "$TMPDIR" ended the run here.
LOG="${TMPDIR:-/tmp}/macrobench-$(date +%s).log"
echo "macrobench: running $CLASS on $SERIAL (variant=$VARIANT)"
set +e
ANDROID_SERIAL="$SERIAL" ./gradlew ":benchmark:connected${VARIANT^}AndroidTest" \
    -Pandroid.testInstrumentationRunnerArguments.class="$CLASS" \
    --console=plain >"$LOG" 2>&1
EXIT=$?
set -e

echo "macrobench: results (median/p50 lines):"
grep -E 'median|p50|Median' "$LOG" | tail -30 || true

OUT="benchmark/build/outputs/connected_android_test_additional_output"
if [ -d "$OUT" ]; then
    echo "macrobench: raw benchmark JSON under $OUT"
fi

if [ "$EXIT" -ne 0 ]; then
    echo "macrobench: FAILED (exit $EXIT) - full log: $LOG"
    exit 1
fi
echo "macrobench: run complete - full log: $LOG"
