#!/usr/bin/env bash
# Fails when a built APK's merged manifest no longer declares a vendor library LiteRT's GPU
# backend needs. From Android 12 an app may open a vendor public library (the OpenCL driver
# among them) only when its manifest declares it with <uses-native-library>; one lost in a
# manifest merge or a flavour override silently puts every on-device model on the CPU, and no
# unit test sees the merged manifest. Reads it with aapt2 from the SDK build-tools.
#
#   tools/check-apk-native-libs.sh <apk>
#
# Exit 0: all declared. Exit 1: some missing (named). Exit 2: no APK, or aapt2 not usable.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
REQUIRED=(libvndksupport.so libOpenCL.so libOpenCL-car.so libOpenCL-pixel.so libcdsprpc.so)

APK="${1:-}"
if [ -z "$APK" ] || [ ! -f "$APK" ]; then
    echo "check-apk-native-libs: no APK at '$APK'" >&2
    exit 2
fi

# The SDK: the first of ANDROID_HOME, ANDROID_SDK_ROOT, sdk.dir in local.properties and the
# default location that has build-tools. sdk.dir uses Java properties escapes on Windows
# (C\:\\Users\\... or C\:/Users/...): an escaped backslash is a path separator, any other
# backslash only escapes the character after it, and a CRLF line ending leaves a CR behind.
SDK_DIR_PROP=""
if [ -f "$ROOT/local.properties" ]; then
    SDK_DIR_PROP=$(grep -E '^sdk\.dir=' "$ROOT/local.properties" | head -1 | cut -d= -f2- \
        | sed -e 's/\\\\/\//g' -e 's/\\//g' | tr -d '\r' || true)
fi
SDK=""
for candidate in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$SDK_DIR_PROP" "${LOCALAPPDATA:-$HOME}/Android/Sdk"; do
    if [ -n "$candidate" ] && [ -d "$candidate/build-tools" ]; then
        SDK="$candidate"
        break
    fi
done

# The newest build-tools by version number (a plain sort puts 9.0.0 above 34.0.0).
AAPT2=""
if [ -n "$SDK" ]; then
    for version in $(ls "$SDK/build-tools" | sort -rV); do
        for tool in "$SDK/build-tools/$version/aapt2" "$SDK/build-tools/$version/aapt2.exe"; do
            if [ -f "$tool" ]; then
                AAPT2="$tool"
                break 2
            fi
        done
    done
fi
if [ -z "$AAPT2" ]; then
    echo "check-apk-native-libs: aapt2 not found under the SDK build-tools (set ANDROID_HOME or sdk.dir in local.properties)" >&2
    exit 2
fi

if ! DUMP="$("$AAPT2" dump xmltree --file AndroidManifest.xml "$APK" 2>&1)"; then
    echo "check-apk-native-libs: aapt2 could not read the manifest of $APK:" >&2
    echo "$DUMP" >&2
    exit 2
fi

# Each declaration prints as an element line followed by its attributes, e.g.
#   E: uses-native-library (line=186)
#     A: http://schemas.android.com/apk/res/android:name(0x01010003)="libOpenCL.so" (Raw: "libOpenCL.so")
# so collect the name attribute of every uses-native-library element.
DECLARED="$(printf '%s\n' "$DUMP" | awk '
    /^[[:space:]]*E: / { inside = ($0 ~ /E: uses-native-library/) }
    inside && /:name\(/ && match($0, /="[^"]*"/) { print substr($0, RSTART + 2, RLENGTH - 3) }
')"

MISSING=()
for lib in "${REQUIRED[@]}"; do
    case $'\n'"$DECLARED"$'\n' in
        *$'\n'"$lib"$'\n'*) ;;
        *) MISSING+=("$lib") ;;
    esac
done

if [ "${#MISSING[@]}" -gt 0 ]; then
    echo "check-apk-native-libs: FAIL - $APK does not declare <uses-native-library> for: ${MISSING[*]}" >&2
    echo "check-apk-native-libs: without them LiteRT cannot open the vendor GPU driver on Android 12+ and every on-device model runs on the CPU (see app/src/main/AndroidManifest.xml)" >&2
    exit 1
fi
echo "check-apk-native-libs: ok - $APK declares ${REQUIRED[*]}"
