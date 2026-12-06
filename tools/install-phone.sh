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
    # Not on PATH: look in the SDK. adb.exe exists only on Windows (Git Bash, MSYS, Cygwin); it
    # used to be the fallback on every OS. The defaults are Android Studio's SDK locations.
    SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
    case "$(uname -s)" in
        MINGW*|MSYS*|CYGWIN*) ADB="${SDK:-${LOCALAPPDATA:-$HOME/AppData/Local}/Android/Sdk}/platform-tools/adb.exe" ;;
        Darwin) ADB="${SDK:-$HOME/Library/Android/sdk}/platform-tools/adb" ;;
        *) ADB="${SDK:-$HOME/Android/Sdk}/platform-tools/adb" ;;
    esac
    [ -x "$ADB" ] || { echo "adb not found on PATH or at $ADB (set ADB=... or ANDROID_HOME)" >&2; exit 2; }
fi
PKG="excp.rikkahub"
args=()
[ -n "$SERIAL" ] && args=(-s "$SERIAL")

[ -f "$APK" ] || { echo "no such apk: $APK" >&2; exit 2; }

# ${args[@]+"${args[@]}"}: bash before 4.4 (macOS's /bin/bash is 3.2) treats an empty array as
# unbound under `set -u`, which ended the script whenever no serial was given.
echo "== install $APK"
"$ADB" ${args[@]+"${args[@]}"} install -r "$APK"

echo "== write the baseline profile now (profileinstaller)"
"$ADB" ${args[@]+"${args[@]}"} shell am broadcast \
    -a androidx.profileinstaller.action.INSTALL_PROFILE \
    "$PKG/androidx.profileinstaller.ProfileInstallReceiver" || echo "profile broadcast failed (continuing)"

echo "== compile against it"
"$ADB" ${args[@]+"${args[@]}"} shell cmd package compile -f -m speed-profile "$PKG"

echo "== done: launch the app once to check it opens"
