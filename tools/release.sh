#!/usr/bin/env bash
# Automates the mechanical release cut documented in docs/releases.md (improve-10 M54).
#
# Usage: tools/release.sh [patch|minor] [--skip-gate]
#   patch  - 2.8.84-myagent (275) -> 2.8.85-myagent (276)   [default]
#   minor  - 2.8.84-myagent (275) -> 2.9.0-myagent (276)
#   --skip-gate: skip the full verify.sh run. Requires ALLOW_UNVERIFIED_RELEASE=1, because
#                a release whose only check is a two-file string compare is not a release.
#   The pre-release gate always runs with --from-scratch: a gate graded on an earlier run's
#   outputs proves nothing about the tree being tagged.
#
# Steps (deep-20 C35/L20-F2 - gate AFTER the row, not before): bump
# app/build.gradle.kts -> `chore: release` commit -> docs table row commit -> FULL gate
# -> :app:assembleFullRelease -> output-metadata assert -> annotated tag -> pin re-check.
# The old order bumped and then gated while the last table row was still the previous
# release, so ReleasesTablePinTest failed by construction and the default path could
# never pass its own gate. Prints the APK path and sha256 at the end.
set -euo pipefail
cd "$(dirname "$0")/.."

# audit/2026-10-29 7.4 - the table row used to be written by a bare `python`, which exists on
# this maintainer's git-bash and not on a stock Debian/CI host. The failure landed AFTER the
# bump commit and the row commit, so a release died half-cut. Resolve once, up front, and name
# the override. PYTHON=... is read before the variable is reused: it used to be reset to "" on
# the line before, so the override never took effect.
PYTHON_OVERRIDE="${PYTHON:-}"
PYTHON=""
for candidate in "$PYTHON_OVERRIDE" python3 python; do
    if [ -n "$candidate" ] && command -v "$candidate" >/dev/null 2>&1; then
        PYTHON="$candidate"
        break
    fi
done
if [ -z "$PYTHON" ]; then
    echo "release.sh: no python interpreter found (tried python3, python; set PYTHON=...)" >&2
    exit 1
fi

BUMP="patch"
SKIP_GATE=0
for arg in "$@"; do
    case "$arg" in
        patch|minor) BUMP="$arg" ;;
        --skip-gate)
            if [ "${ALLOW_UNVERIFIED_RELEASE:-0}" != "1" ]; then
                echo "release.sh: --skip-gate requires ALLOW_UNVERIFIED_RELEASE=1" >&2
                echo "release.sh: the release commit must be gated; run the full lane instead" >&2
                exit 2
            fi
            SKIP_GATE=1 ;;
        *) echo "release.sh: unknown argument: $arg" >&2; exit 2 ;;
    esac
done

if [ -n "$(git status --porcelain)" ]; then
    echo "release.sh: working tree is dirty - commit or stash first" >&2
    exit 1
fi

# Audit 2026-10-18 P0.7.4 - the release identity is asserted, not assumed:
#  1. the table's last row must already describe the CURRENT build.gradle version
#     (otherwise the docs row is stale and ReleasesTablePinTest cannot pass);
#  2. with --skip-gate a recorded full-lane log MUST be supplied (GATE_LOG=...);
#  3. the signed APK is verified with apksigner before tagging.
GRADLE="app/build.gradle.kts"
DOCS="docs/releases.md"
# `|| true` on these lookups: under set -e + pipefail a grep that finds nothing ended the script
# right here, silently, before the message that says what is missing.
LAST_ROW=$(grep -E '^\| v[0-9][^|]*myagent[[:space:]]*\|' "$DOCS" | tail -1 || true)
if [ -z "$LAST_ROW" ]; then
    echo "release.sh: no release row found in $DOCS" >&2
    exit 1
fi
ROW_NAME=$(echo "$LAST_ROW" | awk -F'|' '{v=$4; gsub(/^[ \t]+|[ \t]+$/,"",v); sub(/^v/,"",v); print v}')
ROW_CODE=$(echo "$LAST_ROW" | awk -F'|' '{v=$5; gsub(/^[ \t]+|[ \t]+$/,"",v); print v}')
CUR_CODE=$(grep -oE 'versionCode = [0-9]+' "$GRADLE" | grep -oE '[0-9]+' || true)
CUR_NAME=$(grep -oE 'versionName = "[^"]+"' "$GRADLE" | head -1 | sed -E 's/.*"([^"]+)"/\1/' || true)
if [ -z "$CUR_CODE" ] || [ -z "$CUR_NAME" ]; then
    echo "release.sh: no versionCode / versionName found in $GRADLE" >&2
    exit 1
fi
if [ "$ROW_NAME" != "$CUR_NAME" ] || [ "$ROW_CODE" != "$CUR_CODE" ]; then
    echo "release.sh: $DOCS is stale - last row is v$ROW_NAME ($ROW_CODE), build.gradle is v$CUR_NAME ($CUR_CODE)" >&2
    echo "release.sh: append the missing row(s) and re-run (a tag cut on drifted docs is untraceable)" >&2
    exit 1
fi
echo "release.sh: docs row matches build.gradle (v$CUR_NAME, $CUR_CODE)"
# --- read current version (validated against the docs row above) ---
CODE="$CUR_CODE"
NAME="$CUR_NAME"
BASE="${NAME%-myagent}"
IFS='.' read -r MA MI PA <<<"$BASE"

NEXT_CODE=$((CODE + 1))
if [ "$BUMP" = "minor" ]; then
    NEXT_NAME="$MA.$((MI + 1)).0-myagent"
else
    NEXT_NAME="$MA.$MI.$((PA + 1))-myagent"
fi

echo "release.sh: $NAME ($CODE) -> $NEXT_NAME ($NEXT_CODE)"
if [ -t 0 ]; then
    read -r -p "proceed? [y/N] " OK
    [ "${OK:-n}" = "y" ] || { echo "aborted"; exit 1; }
fi

# --- bump ---
sed -i "s/versionCode = $CODE/versionCode = $NEXT_CODE/" "$GRADLE"
sed -i "s/versionName = \"$NAME\"/versionName = \"$NEXT_NAME\"/" "$GRADLE"

# --- release commit (bump alone; the bump must be committed before the gate so an
# abort never leaves a dirty tree carrying half a release) ---
git add "$GRADLE"
git commit -q -m "chore: release $NEXT_NAME ($NEXT_CODE)" -m "Cut by tools/release.sh."
RELEASE_COMMIT=$(git rev-parse --short HEAD)
echo "release.sh: release commit $RELEASE_COMMIT"

# --- table row (committed BEFORE the gate: ReleasesTablePinTest compares the bumped
# version against the LAST row, so the row must exist by the time the gate runs) ---
ROW="| v$NEXT_NAME | \`$RELEASE_COMMIT\` | $NEXT_NAME | $NEXT_CODE | $(date +%Y-%m-%d) |"
ANCHOR=$(grep -E '^\| v[0-9].*myagent' docs/releases.md | tail -1)
"$PYTHON" - "$ROW" "$ANCHOR" "$NEXT_CODE" "$NEXT_NAME" <<'PY'
import re
import sys

row, anchor, next_code, next_name = sys.argv[1:5]
p = "docs/releases.md"
raw = open(p, "rb").read().decode("utf-8")
eol = "\r\n" if "\r\n" in raw[:2000] else "\n"
assert raw.count(anchor) == 1, "anchor row not unique"
raw = raw.replace(anchor, anchor + eol + row, 1)

# DocDriftTest compares the `current:` line in the "How a release is cut" preamble against
# app/build.gradle.kts. Appending the row without moving this line fails the gate two stages in -
# that is what happened on 2.8.92, so the bump and this rewrite now happen together.
# The line reads (current: `283` / \"2.8.92-myagent\") - the code in backticks, the
# name in escaped quotes - so match the parenthesised span rather than the quoting.
pattern = re.compile(r'\(current: [^)]*\)')
assert pattern.search(raw), "current: line not found in docs/releases.md"
repl = '(current: `%s` / `' + chr(34) + '%s' + chr(34) + '`)'
raw = pattern.sub(repl % (next_code, next_name), raw, count=1)

open(p, "wb").write(raw.encode("utf-8"))
print("release.sh: table row appended; current: line -> %s / %s" % (next_code, next_name))
PY
git add docs/releases.md
git commit -q -m "docs: release table row for v$NEXT_NAME ($NEXT_CODE)"
DOCS_COMMIT=$(git rev-parse --short HEAD)
echo "release.sh: docs row commit $DOCS_COMMIT"
if [ "$(git rev-parse --short HEAD~1)" != "$RELEASE_COMMIT" ]; then
    echo "release.sh: release commit is not the parent of the docs row commit - tag target would be ambiguous" >&2
    exit 1
fi

# --- gate (now sees version == last row and can actually pass) ---
if [ "$SKIP_GATE" -eq 0 ]; then
    echo "release.sh: running the full gate from scratch..."
    bash tools/verify.sh --from-scratch
else
    # Audit 2026-10-18 P0.7.4 - an env flag is not evidence. Require the recorded log.
    if [ -z "${GATE_LOG:-}" ] || [ ! -f "${GATE_LOG}" ]; then
        echo "release.sh: --skip-gate requires GATE_LOG=<path to a recorded full-lane log>" >&2
        echo "release.sh: e.g. GATE_LOG=.hermes/verify/20261018-0200-full-scratch.log ALLOW_UNVERIFIED_RELEASE=1 ..." >&2
        exit 2
    fi
    if ! grep -q "lane=full" "$GATE_LOG" || ! grep -q "all gates green" "$GATE_LOG"; then
        echo "release.sh: $GATE_LOG is not a green full-lane log (need lane=full + 'all gates green')" >&2
        exit 2
    fi
    echo "release.sh: --skip-gate - citing green full-lane log $GATE_LOG"
    echo "release.sh: WARNING - the tree may have changed since that log was recorded"
fi

# --- APK ---
./gradlew :app:assembleFullRelease --console=plain -Prikkahub.gitSha="$(git rev-parse --short=9 HEAD)"
META="app/build/outputs/apk/full/release/output-metadata.json"
grep -q "\"versionCode\": $NEXT_CODE" "$META"
grep -q "\"versionName\": \"$NEXT_NAME\"" "$META"
# audit/2026-10-29 10.2 - the flavour prefixes the file: the arm64 artefact is
# `app-full-arm64-v8a-release.apk`, not `app-arm64-v8a-release.apk`. The hardcoded path made
# sha256sum the step that killed the cut, one line after a signed APK had been built and before
# the tag, so 2.8.93 had to be finished by hand. Resolve the artefact instead of naming it, and
# fail with a message that says what is on disk. (`|| true`: with no match, ls fails and
# pipefail used to end the script here, before that message.)
APK=$(ls app/build/outputs/apk/full/release/*arm64-v8a-release.apk 2>/dev/null | head -1 || true)
if [ -z "$APK" ] || [ ! -f "$APK" ]; then
    echo "release.sh: no arm64 release APK under app/build/outputs/apk/full/release/" >&2
    ls -la app/build/outputs/apk/full/release/ >&2 || true
    exit 1
fi
if command -v sha256sum >/dev/null 2>&1; then
    SHA=$(sha256sum "$APK" | awk '{print $1}')
else
    SHA="(sha256 unavailable)"
fi
echo "release.sh: APK $APK"
echo "release.sh: sha256 $SHA"

# Audit 2026-10-18 P0.7.4 - a release that is not signed cannot be installed/upgraded
# over the previous build, and the old script only grepped output-metadata.json.
SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$SDK_DIR" ] && [ -f local.properties ]; then
    # audit/2026-10-29 10.1 - `sdk.dir` on Windows is written with Java-style escapes
    # (`sdk.dir=C\:/Users/...`), and the sed that decoded them produced `C/:/Users/...` or
    # dropped every separator: apksigner was then never found, the script exited AFTER
    # building a correctly signed APK but BEFORE tagging it, and the release was left half-cut
    # with the bump and the table row already committed. Escaping is the bug, so escaping is
    # not the tool: the only backslashes in this value are escapes, so they are deleted by
    # their octal code (\134 = backslash, \015 = CR from the .properties line ending).
    SDK_DIR=$(grep -E '^sdk\.dir=' local.properties | head -1 | cut -d= -f2- | tr -d '\134\015' || true)
    SDK_DIR=$(printf '%s' "$SDK_DIR" | sed -e 's/^[[:space:]]*//')
fi
# A machine with ANDROID_HOME unset and no sdk.dir still has a default SDK location.
if [ -z "$SDK_DIR" ] && [ -d "${LOCALAPPDATA:-$HOME}/Android/Sdk" ]; then
    SDK_DIR="${LOCALAPPDATA:-$HOME}/Android/Sdk"
fi
# A machine with ANDROID_HOME unset and no sdk.dir still has a default SDK location.
if [ -z "$SDK_DIR" ] && [ -d "${LOCALAPPDATA:-$HOME}/Android/Sdk" ]; then
    SDK_DIR="${LOCALAPPDATA:-$HOME}/Android/Sdk"
fi
# A machine with ANDROID_HOME unset and no sdk.dir still has a default SDK location; look there
# rather than declaring the APK unverifiable.
if [ -z "$SDK_DIR" ] && [ -d "${LOCALAPPDATA:-$HOME}/Android/Sdk" ]; then
    SDK_DIR="${LOCALAPPDATA:-$HOME}/Android/Sdk"
fi
APKSIGNER=""
if [ -n "$SDK_DIR" ]; then
    for candidate in "$SDK_DIR"/build-tools/*/apksigner.bat "$SDK_DIR"/build-tools/*/apksigner; do
        if [ -f "$candidate" ]; then APKSIGNER="$candidate"; fi
    done
fi
if [ -z "$APKSIGNER" ]; then
    echo "release.sh: apksigner not found (set ANDROID_HOME or sdk.dir in local.properties)" >&2
    [ "${ALLOW_UNSIGNED_APK:-0}" = "1" ] || exit 1
elif "$APKSIGNER" verify --print-certs "$APK" >/dev/null 2>&1; then
    echo "release.sh: APK signature verified ($APKSIGNER)"
else
    echo "release.sh: APK is NOT signed or its signature is invalid: $APK" >&2
    [ "${ALLOW_UNSIGNED_APK:-0}" = "1" ] || exit 1
    echo "release.sh: ALLOW_UNSIGNED_APK=1 - continuing unsigned (release notes must say so)"
fi
# The merged manifest must still declare the vendor GPU libraries LiteRT opens; without them
# every on-device model quietly runs on the CPU (see the script).
bash tools/check-apk-native-libs.sh "$APK"

# --- tag ---
# deep-10 D10 M4 - the table records the release commit, so the tag must point at it too.
# Tagging HEAD here used to tag the docs-row commit one step later.
git tag -a "v$NEXT_NAME" "$RELEASE_COMMIT" -m "local fork release $NEXT_NAME ($NEXT_CODE)"
TAGGED=$(git rev-parse --short "v$NEXT_NAME^{commit}")
if [ "$TAGGED" != "$RELEASE_COMMIT" ]; then
    echo "release.sh: tag points at $TAGGED, expected $RELEASE_COMMIT" >&2
    exit 1
fi
echo "release.sh: tagged v$NEXT_NAME -> $TAGGED"

# --- pin re-check ---
# deep-10 D10 H4 - do NOT run a filtered test here: Gradle replaces
# app/build/test-results/testFullDebugUnitTest with that single suite, which made the next
# gate's XML scan read a one-test app module. The full lane above already ran the pin.
ROW_CHECK="| v$NEXT_NAME | \`$RELEASE_COMMIT\` |"
if ! grep -qF "$ROW_CHECK" docs/releases.md; then
    echo "release.sh: release table row does not record $RELEASE_COMMIT" >&2
    exit 1
fi
echo "release.sh: done - $NEXT_NAME ($NEXT_CODE) tagged at $RELEASE_COMMIT, row committed"
