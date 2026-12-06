#!/usr/bin/env bash
# 2026-10-12 (improvement I1.2) - run the reconciler/migration instrumented suite on an
# attached device or emulator. Skips cleanly (exit 0) when no ready device exists; exits 1
# on real test failures. No interpreter deps (same rule as verify.sh).
#
# Usage:  tools/verify-instrumented.sh [--boot <avd-name>] [--extended] [--allow-no-device]
#   --boot: start that AVD headless and wait for it to boot (up to ~5 min) before running.
#   --extended: also run the 14 remaining instrumented classes (the migration chain, hops
#            11/20/23/30, AgentRunDao, BackupManager, DatabaseBackup, MemoryMaintenancePrune,
#            MessageNodeStats, MessageRedoQuery, DocEngineDevice, CronBootRecovery,
#            CronJobWorker) - the default list is the fast reconciler set (6 classes); the
#            extended set makes it the full on-device sweep of all 20 :app instrumented classes.
#            MessageRedoQueryTest is the only check of getRedoCountsPerDay's SQL (JSON functions
#            the JVM's SQLite lacks); one DocEngineDeviceTest case needs API 35+ (@SdkSuppress).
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
EXTENDED=0
ALLOW_NO_DEVICE=0
while [ $# -gt 0 ]; do
    case "$1" in
        --boot)
            if [ $# -lt 2 ] || [ -z "${2:-}" ]; then
                echo "verify-instrumented: --boot requires an AVD name" >&2
                exit 2
            fi
            BOOT_AVD="$2"
            shift 2
            ;;
        --extended)
            EXTENDED=1
            shift
            ;;
        --allow-no-device)
            ALLOW_NO_DEVICE=1
            shift
            ;;
        *)
            echo "verify-instrumented: unknown argument: $1" >&2
            echo "usage: tools/verify-instrumented.sh [--boot <avd>] [--extended] [--allow-no-device]" >&2
            exit 2
            ;;
    esac
done

if [ -n "$BOOT_AVD" ]; then
    echo "verify-instrumented: starting emulator @$BOOT_AVD (headless)..."
    "$SDK/emulator/emulator" "@$BOOT_AVD" -no-window -no-audio -no-boot-anim -no-snapshot \
        -gpu swiftshader_indirect >/dev/null 2>&1 &
fi

# Without --boot, check only briefly for an already-running device (nothing is coming);
# with --boot, wait up to ~5 min for the emulator to finish booting.
if [ -n "$BOOT_AVD" ]; then ATTEMPTS=60; else ATTEMPTS=2; fi
SERIAL=""
# Emulators only. connectedAndroidTest uninstalls the app under test, which destroys its data
# and Keystore-held API keys. A real phone is never picked, even when it is the only device.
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
    # deep-10 D10-H1 - a silent skip is how "instrumented tests pass" became untrue. Refusing by
    # default means a release step cannot confuse "not run" with "green"; pass --allow-no-device
    # for a desktop pre-check.
    # Audit 2026-10-18 P0.7.6 - the flag used to be parsed inside the fallback arm and then
    # unconditionally exited 2, so the documented clean skip was impossible.
    if [ "$ALLOW_NO_DEVICE" = "1" ]; then
        echo "verify-instrumented: [skip] no ready emulator attached (--allow-no-device)"
        exit 0
    fi
    echo "verify-instrumented: FAIL - no ready emulator attached (real phones are never used) and --allow-no-device was not given" >&2
    exit 1
fi

CLASSES="me.rerere.rikkahub.data.db.ImportedDatabaseReconcilerLegacyPathTest,me.rerere.rikkahub.data.db.ImportedDatabaseReconcilerTest,me.rerere.rikkahub.data.db.dao.MemoryOrphanPruneTest,me.rerere.rikkahub.data.db.dao.MessageEmbeddingWindowTest,me.rerere.rikkahub.data.db.migrations.Migration_47_48_Test,me.rerere.rikkahub.data.sync.StagedWalMergeTest"
if [ "$EXTENDED" = "1" ]; then
    CLASSES="$CLASSES,me.rerere.rikkahub.data.db.migrations.MigrationChainTest,me.rerere.rikkahub.data.db.migrations.Migration_11_12_Test,me.rerere.rikkahub.data.db.migrations.Migration_20_21_Test,me.rerere.rikkahub.data.db.migrations.Migration_23_24_Test,me.rerere.rikkahub.data.db.migrations.Migration_30_31_Test,me.rerere.rikkahub.data.agentrun.AgentRunDaoTest,me.rerere.rikkahub.data.sync.BackupManagerTest,me.rerere.rikkahub.data.sync.DatabaseBackupTest,me.rerere.rikkahub.data.db.dao.MemoryMaintenancePruneTest,me.rerere.rikkahub.data.db.dao.MessageNodeStatsTest,me.rerere.rikkahub.data.db.dao.MessageRedoQueryTest,me.rerere.rikkahub.data.documents.DocEngineDeviceTest,me.rerere.rikkahub.service.CronBootRecoveryInstrumentedTest,me.rerere.rikkahub.service.CronJobWorkerInstrumentedTest"
    echo "verify-instrumented: --extended - full instrumented sweep ($CLASSES)"
fi
echo "verify-instrumented: running instrumented suite on $SERIAL"
# ANDROID_SERIAL pins the run to that emulator; without it Gradle runs on every attached device.
ANDROID_SERIAL="$SERIAL" ./gradlew :app:connectedFullDebugAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.class="$CLASSES" \
    --console=plain

RESULT_DIR="app/build/outputs/androidTest-results/connected/debug"
FAILED="$(grep -rEl 'failures="[1-9]|errors="[1-9]' --include='*.xml' "$RESULT_DIR" 2>/dev/null | sort -u || true)"
if [ -n "$FAILED" ]; then
    echo "verify-instrumented: failing instrumented results found:"
    echo "$FAILED"
    exit 1
fi
echo "verify-instrumented: reconciler suite green on $SERIAL"
