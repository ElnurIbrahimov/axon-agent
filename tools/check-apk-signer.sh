#!/usr/bin/env bash
# Fails unless an APK is signed by this fork's release key, and only by it (S12). `apksigner verify`
# alone accepts any valid signature: a debug-signed or throwaway-signed APK passed it, and the
# mistake showed only when the phone refused the upgrade (or an uninstall wiped the app's data and
# its Keystore-held keys). This compares the signer certificate's SHA-256 with the pinned one.
#
#   tools/check-apk-signer.sh <apk>          check one APK (APKSIGNER=... overrides the lookup)
#   tools/check-apk-signer.sh --self-test    prove the comparison on canned apksigner output
#
# Exit 0: signed by the release key alone. 1: another key, several signers, or not signed.
# 2: no APK, or apksigner not found.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

# The release key's certificate (CN=RikkaHub Personal), as `apksigner verify --print-certs` prints
# it; recorded from the signed releases since 2.8.2. A new key is a new pin, in the same commit.
RELEASE_CERT_SHA256="99762e6d0dbe55899888a3996a80bb63b6e0ef8618753c05cab501171948fb01"

# Reads `apksigner verify --print-certs` output on stdin and says whose key signed it.
# Returns 0 only for exactly one signer whose certificate is the release key's.
signer_verdict() {
    local out digests count
    out="$(cat)"
    digests="$(printf '%s\n' "$out" \
        | sed -n -E 's/^Signer #[0-9]+ certificate SHA-256 digest: *([0-9A-Fa-f]+).*$/\1/p' \
        | tr 'A-F' 'a-f')"
    count="$(printf '%s\n' "$digests" | grep -c . || true)"
    if [ "$count" -eq 0 ]; then
        echo "no signer certificate in the apksigner output"
        return 1
    fi
    if [ "$count" -gt 1 ]; then
        echo "$count signers; a release has exactly one"
        return 1
    fi
    if [ "$digests" != "$RELEASE_CERT_SHA256" ]; then
        echo "signed by $digests, not by the release key $RELEASE_CERT_SHA256"
        return 1
    fi
    echo "signed by the release key ($RELEASE_CERT_SHA256)"
}

self_test() {
    local bad=0 total=0
    expect() {
        local want="$1" label="$2" input="$3" got=0
        total=$((total + 1))
        printf '%s\n' "$input" | signer_verdict >/dev/null || got=$?
        if [ "$want" = "ok" ] && [ "$got" -ne 0 ]; then echo "check-apk-signer self-test: '$label' was refused"; bad=1; fi
        if [ "$want" = "refused" ] && [ "$got" -eq 0 ]; then echo "check-apk-signer self-test: '$label' was accepted"; bad=1; fi
    }
    local release_lines debug_lines
    release_lines="Signer #1 certificate DN: CN=RikkaHub Personal
Signer #1 certificate SHA-256 digest: $RELEASE_CERT_SHA256
Signer #1 certificate SHA-1 digest: 0000000000000000000000000000000000000000"
    debug_lines="Signer #1 certificate DN: C=US, O=Android, CN=Android Debug
Signer #1 certificate SHA-256 digest: 1111111111111111111111111111111111111111111111111111111111111111"
    expect ok "the release key" "$release_lines"
    expect ok "the release key, upper case" "Signer #1 certificate SHA-256 digest: $(printf '%s' "$RELEASE_CERT_SHA256" | tr 'a-f' 'A-F')"
    expect refused "a debug key" "$debug_lines"
    expect refused "the release key and a second signer" "$release_lines
Signer #2 certificate SHA-256 digest: 2222222222222222222222222222222222222222222222222222222222222222"
    expect refused "no signer at all" "DOES NOT VERIFY"
    if [ "$bad" -eq 0 ]; then
        echo "check-apk-signer self-test: ok ($total/$total)"
    else
        echo "check-apk-signer self-test: FAILED - a wrongly signed APK could pass the release check"
    fi
    return "$bad"
}

if [ "${1:-}" = "--self-test" ]; then
    self_test
    exit $?
fi

APK="${1:-}"
if [ -z "$APK" ] || [ ! -f "$APK" ]; then
    echo "check-apk-signer: no APK at '$APK'" >&2
    exit 2
fi

# apksigner: APKSIGNER, else the newest SDK build-tools. The SDK is the first of ANDROID_HOME,
# ANDROID_SDK_ROOT, sdk.dir in local.properties and the default location that has build-tools.
# sdk.dir uses Java properties escapes on Windows (C\:\\Users\\... or C\:/Users/...): an escaped
# backslash is a path separator, any other backslash only escapes the character after it, and a
# CRLF line ending leaves a CR behind (same reading as check-apk-native-libs.sh).
APKSIGNER="${APKSIGNER:-}"
if [ -z "$APKSIGNER" ]; then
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
    if [ -n "$SDK" ]; then
        for version in $(ls "$SDK/build-tools" | sort -rV); do
            for tool in "$SDK/build-tools/$version/apksigner" "$SDK/build-tools/$version/apksigner.bat"; do
                if [ -f "$tool" ]; then
                    APKSIGNER="$tool"
                    break 2
                fi
            done
        done
    fi
fi
if [ -z "$APKSIGNER" ]; then
    echo "check-apk-signer: apksigner not found under the SDK build-tools (set ANDROID_HOME, sdk.dir in local.properties, or APKSIGNER)" >&2
    exit 2
fi

if ! CERTS="$("$APKSIGNER" verify --print-certs "$APK" 2>&1)"; then
    echo "check-apk-signer: FAIL - $APK is not signed or its signature is invalid:" >&2
    printf '%s\n' "$CERTS" >&2
    exit 1
fi
if ! VERDICT="$(printf '%s\n' "$CERTS" | signer_verdict)"; then
    echo "check-apk-signer: FAIL - $APK: $VERDICT" >&2
    echo "check-apk-signer: a phone with the current release installed refuses this APK as an update" >&2
    exit 1
fi
echo "check-apk-signer: ok - $APK $VERDICT"
