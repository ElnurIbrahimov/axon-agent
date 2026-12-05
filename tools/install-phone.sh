#!/usr/bin/env bash
# Installs a release APK on a device over adb and compiles it right away (F15).
#
# A plain `adb install -r` leaves the app running from its baseline profile only until the
# phone's overnight dexopt job compiles it, so the first day after an install feels slower than
# the build is. This asks the profile installer to write the profile now and compiles against it.
#
# Usage: tools/install-phone.sh <apk> [serial]
set -euo pipefail

APK="${1:?usage: tools/install-phone.sh <apk> [serial]}"
SERIAL="${2:-}"
ADB="${ADB:-adb}"
if ! command -v "$ADB" >/dev/null 2>&1; then
    ADB="${ANDROID_HOME:-$HOME/AppData/Local/Android/Sdk}/platform-tools/adb.exe"
fi
PKG="excp.rikkahub"
args=()
[ -n "$SERIAL" ] && args=(-s "$SERIAL")

[ -f "$APK" ] || { echo "no such apk: $APK" >&2; exit 2; }

echo "== install $APK"
"$ADB" "${args[@]}" install -r "$APK"

echo "== write the baseline profile now (profileinstaller)"
"$ADB" "${args[@]}" shell am broadcast \
    -a androidx.profileinstaller.action.INSTALL_PROFILE \
    "$PKG/androidx.profileinstaller.ProfileInstallReceiver" || echo "profile broadcast failed (continuing)"

echo "== compile against it"
"$ADB" "${args[@]}" shell cmd package compile -f -m speed-profile "$PKG"

echo "== done: launch the app once to check it opens"
