#!/usr/bin/env bash
# Release smoke: install the minified (R8) release build on the test emulator, launch it, and
# check that it is still alive with no FATAL in logcat. No gate launched an R8 build before;
# two release-only crashes (llama TokenSink, Shizuku) were found on the phone instead.
#
#   tools/release-smoke.sh                          # build fullRelease, install, launch
#   tools/release-smoke.sh --skip-build             # reuse the APK already in app/build
#   tools/release-smoke.sh --upgrade-from OLD.apk   # install OLD first, launch it (it creates
#                                                   # its database at the old schema), then
#                                                   # install the new build over it and launch:
#                                                   # every migration runs through the real
#                                                   # production open path (requery + FTS)
#
# Never point this at the phone: it uninstalls the app first when --fresh is given, and the
# default serial is the emulator. ANDROID_SERIAL overrides it.
set -euo pipefail
cd "$(dirname "$0")/.."

SERIAL="${ANDROID_SERIAL:-emulator-5554}"
PKG="excp.rikkahub"
APK="app/build/outputs/apk/full/release/app-full-x86_64-release.apk"
BUILD=1
FRESH=0
OLD_APK=""
WAIT_S=15

while [ $# -gt 0 ]; do
  case "$1" in
    --skip-build) BUILD=0 ;;
    --fresh) FRESH=1 ;;
    --apk) APK="$2"; shift ;;
    --upgrade-from) OLD_APK="$2"; shift ;;
    *) echo "unknown option: $1" >&2; exit 2 ;;
  esac
  shift
done

case "$SERIAL" in
  emulator-*) ;;
  *) echo "release-smoke: refusing to run on $SERIAL (emulator only)" >&2; exit 2 ;;
esac

ADB=(adb -s "$SERIAL")
"${ADB[@]}" get-state >/dev/null || { echo "release-smoke: $SERIAL not connected" >&2; exit 2; }

if [ "$BUILD" -eq 1 ]; then
  ./gradlew :app:assembleFullRelease --console=plain
  ./gradlew --stop >/dev/null 2>&1 || true
fi
[ -f "$APK" ] || { echo "release-smoke: missing $APK" >&2; exit 2; }
# The merged manifest must still declare the vendor GPU libraries LiteRT opens; without them
# every on-device model quietly runs on the CPU (see the script).
bash tools/check-apk-native-libs.sh "$APK"

launch_and_check() {
  local label="$1"
  "${ADB[@]}" logcat -c
  "${ADB[@]}" shell am start -W -n "$PKG/me.rerere.rikkahub.RouteActivity" >/dev/null
  sleep "$WAIT_S"
  local pid fatal
  pid="$("${ADB[@]}" shell pidof "$PKG" | tr -d '\r' || true)"
  fatal="$("${ADB[@]}" logcat -d -b crash,main '*:E' | grep -c -E 'FATAL EXCEPTION|AndroidRuntime.*Process: '"$PKG" || true)"
  local migration
  migration="$("${ADB[@]}" logcat -d '*:W' | grep -c -E 'Migration didn.t properly handle|A migration from .* was required|IllegalStateException: Room' || true)"
  # A crash on a previous start sends the next launch to SafeModeActivity: alive but broken.
  local safe
  safe="$("${ADB[@]}" shell dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity' | grep -c SafeModeActivity || true)"
  echo "release-smoke [$label]: pid=${pid:-none} fatal=$fatal migration_errors=$migration safe_mode=$safe"
  if [ -z "$pid" ] || [ "$fatal" -ne 0 ] || [ "$migration" -ne 0 ] || [ "$safe" -ne 0 ]; then
    "${ADB[@]}" logcat -d -b crash | tail -40
    return 1
  fi
}

if [ "$FRESH" -eq 1 ] || [ -n "$OLD_APK" ]; then
  "${ADB[@]}" uninstall "$PKG" >/dev/null 2>&1 || true
fi

if [ -n "$OLD_APK" ]; then
  "${ADB[@]}" install -r "$OLD_APK" >/dev/null
  launch_and_check "old build"
  "${ADB[@]}" shell am force-stop "$PKG"
fi

"${ADB[@]}" install -r "$APK" >/dev/null
launch_and_check "new build"
echo "release-smoke: OK"
