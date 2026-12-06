#!/usr/bin/env bash
# dig 10 F-11 / Phase 11 - baseline-profile freshness guard. The shipped profile names
# classes and methods; after refactors those entries can go stale (a renamed controller
# keeps its dead profile entries while the new class is never covered). WARN-ONLY heuristic:
# report profile classes whose simple name is declared nowhere in the Kotlin sources.
# Pass --strict to exit 1 when any are missing.
set -euo pipefail
cd "$(dirname "$0")/.."

PROFILE="app/src/main/baselineProfiles/baseline-prof.txt"
STRICT=0
[ "${1:-}" = "--strict" ] && STRICT=1

if [ ! -f "$PROFILE" ]; then
    echo "profile-liveness: no baseline profile at $PROFILE"
    exit 0
fi

WORK="$(mktemp)"
DECLARED="$(mktemp)"
trap 'rm -f "$WORK" "$DECLARED"' EXIT

# Every class/object/interface simple name declared anywhere in the Kotlin sources.
SRC_DIRS=""
for d in app/src ai/src search/src common/src local-llm/src videogen/src speech/src highlight/src material3/src oauth/src llama-cpp/src workspace/src document/src; do
    [ -d "$d" ] && SRC_DIRS="$SRC_DIRS $d"
done
# shellcheck disable=SC2086
grep -rhoE '(class|object|interface) [A-Za-z0-9_]+' --include='*.kt' $SRC_DIRS \
    | awk '{print $2}' | sort -u > "$DECLARED"

# HSPL<class>-><method> and L<class>; strip flags + inner-class/lambda suffixes; app classes;
# drop file-facade / generated names that never exist as declarations (XxxKt, Room _Impl,
# Hilt _Factory/_GeneratedInjector/_HiltModules, Compose singletons, WhenMappings).
# me/rerere/hugeicons is the icon library the app depends on (not in these sources), so its
# classes are left out: a profile generated from the running app names them.
grep -oE '(HSPL|L)me/rerere/[A-Za-z0-9/$_]+' "$PROFILE" \
    | grep -vE '^(HSPL|L)me/rerere/hugeicons/' \
    | sed -E 's/^HSPL//; s/^L//' \
    | sed -E 's/\$.*$//' \
    | sed -E 's#^.*/##' \
    | grep -vE '(Kt|_Impl|_Factory|_GeneratedInjector|_HiltModules|_HiltComponents|_MembersInjector|HiltWrapper|_Metadata|_Proto|ComposableSingletons|WhenMappings|_Provide.*Factory)$' \
    | sort -u > "$WORK"

TOTAL=0
MISSING=0
MISSING_LIST=""
while IFS= read -r base; do
    [ -n "$base" ] || continue
    TOTAL=$((TOTAL + 1))
    if ! grep -qx "$base" "$DECLARED"; then
        MISSING=$((MISSING + 1))
        if [ "$MISSING" -le 25 ]; then MISSING_LIST="${MISSING_LIST}  ${base}\n"; fi
    fi
done < "$WORK"

echo "profile-liveness: checked $TOTAL app classes from the baseline profile; $MISSING are declared nowhere in sources"
if [ "$MISSING" -gt 0 ]; then
    echo "profile-liveness: stale entries (first 25):"
    printf "%b" "$MISSING_LIST"
    echo "profile-liveness: regenerate the profile (see docs/references/startup-baseline.md) after refactors."
    [ "$STRICT" -eq 1 ] && exit 1
fi
exit 0
