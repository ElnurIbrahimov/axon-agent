#!/usr/bin/env bash
# A full copy of this repository (every branch, every commit) as one git bundle, kept in two
# places so losing the laptop does not lose the code:
#   1. $BACKUP_DIR/axon-agent-<yyyyMMdd-HHmm>.bundle   (default ~/backups, outside the repo)
#   2. /sdcard/Documents/Axon-code-backup/ on the phone, when it is connected over adb
#
# Restore anywhere with:  git clone <file>.bundle axon-agent
#
# The phone step only ADDS one file to Documents (adb push); nothing else on the phone is
# touched. Older bundles are kept; delete them by hand when you no longer want them.
set -euo pipefail

cd "$(dirname "$0")/.."

BACKUP_DIR="${BACKUP_DIR:-$HOME/backups}"
PHONE_DIR="/sdcard/Documents/Axon-code-backup"
ADB="${ADB:-$(command -v adb || echo "${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb")}"

mkdir -p "$BACKUP_DIR"
bundle="$BACKUP_DIR/axon-agent-$(date +%Y%m%d-%H%M).bundle"

git bundle create "$bundle" --all
git bundle verify "$bundle" >/dev/null
echo "laptop copy: $bundle ($(du -h "$bundle" | cut -f1)), verified"

if [ -x "$ADB" ] && "$ADB" get-state >/dev/null 2>&1; then
    MSYS_NO_PATHCONV=1 "$ADB" shell mkdir -p "$PHONE_DIR"
    MSYS_NO_PATHCONV=1 "$ADB" push "$bundle" "$PHONE_DIR/" >/dev/null
    local_size=$(stat -c %s "$bundle")
    phone_size=$(MSYS_NO_PATHCONV=1 "$ADB" shell stat -c %s "$PHONE_DIR/$(basename "$bundle")" | tr -d '\r')
    if [ "$local_size" = "$phone_size" ]; then
        echo "phone copy: $PHONE_DIR/$(basename "$bundle"), same size as the laptop copy"
    else
        echo "phone copy is incomplete ($phone_size of $local_size bytes)" >&2
        exit 1
    fi
else
    echo "phone not connected: skipped the phone copy (run again with the phone plugged in)"
fi
