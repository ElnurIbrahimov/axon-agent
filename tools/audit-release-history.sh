#!/usr/bin/env bash
# Audit 2026-10-18 P0.7.5 - release identity is data, check it.
#
# Every release tag must point at a `chore: release <version> (<code>)` commit, and that
# commit must be recorded in the docs/releases.md table. The audits found 7 of 89 recent
# tags pointing at the docs-row commit instead of the release commit: the tag, the table
# and the APK then describe different trees, and only the person who cut the release can
# reconstruct which one shipped.
#
# Tags whose commit date predates RELEASE_AUDIT_CUTOFF (default 2026-10-18, when
# tools/release.sh started asserting this) are reported as legacy exceptions and do not
# fail the run; everything after the cutoff must comply.
#
# Usage: tools/audit-release-history.sh [--strict]
#   --strict: also fail on legacy (pre-cutoff) violations.
set -euo pipefail
cd "$(dirname "$0")/.."

CUTOFF="${RELEASE_AUDIT_CUTOFF:-2026-10-18}"
STRICT=0
for arg in "$@"; do
    case "$arg" in
        --strict) STRICT=1 ;;
        *) echo "audit-release-history.sh: unknown argument: $arg" >&2; exit 2 ;;
    esac
done

CHECKED=0
LEGACY=0
FAILED=0

for tag in $(git tag -l 'v*-myagent' --sort=creatordate); do
    commit=$(git rev-parse "${tag}^{commit}")
    short=$(git rev-parse --short "$commit")
    date=$(git log -1 --format=%cs "$commit")
    subject=$(git log -1 --format=%s "$commit")
    name="${tag#v}"

    row_ok=0
    row=$(grep -F "\`$short\`" docs/releases.md | head -1 || true)
    if [ -n "$row" ]; then row_ok=1; fi

    # audit/2026-10-29 7.1 - the real invariant is "the tagged tree IS this release", so it is
    # read from the tagged tree instead of inferred from a commit-message pattern. The pattern was
    # a proxy: 2.8.90's bump landed as `chore(release): ...` and 2.8.92's as `fix(release): ...`,
    # and both were flagged while the tree they point at was correct. A version-name check cannot
    # be satisfied by wording, and a commit that ships 2.8.92 under another subject is still the
    # commit that shipped 2.8.92.
    bump_ok=0
    if git show "$commit:app/build.gradle.kts" 2>/dev/null | grep -qF "versionName = \"$name\""; then
        bump_ok=1
    fi
    # The code from the table row must be in the same tree: tag, table and APK describe one build.
    code=""
    if [ -n "$row" ]; then
        code=$(printf '%s' "$row" | awk -F'|' '{gsub(/[ \t]/,"",$5); print $5}')
    fi
    code_ok=0
    if [ -n "$code" ] && git show "$commit:app/build.gradle.kts" 2>/dev/null | grep -qE "versionCode = $code\b"; then
        code_ok=1
    fi

    release_ok=$bump_ok

    if [ "$row_ok" -eq 1 ] && [ "$release_ok" -eq 1 ] && [ "$code_ok" -eq 1 ]; then
        CHECKED=$((CHECKED + 1))
        continue
    fi

    if [[ "$date" < "$CUTOFF" ]]; then
        LEGACY=$((LEGACY + 1))
        echo "audit: LEGACY   $tag -> $short ($date) row=$row_ok bump=$bump_ok code=$code_ok: $subject"
        if [ "$STRICT" -eq 1 ]; then FAILED=1; fi
    else
        FAILED=1
        echo "audit: VIOLATION $tag -> $short ($date) row=$row_ok bump=$bump_ok code=$code_ok: $subject"
    fi
done

# audit/2026-10-29 7.1 - the reverse direction. Every `vX.Y.Z-myagent` row in the table must have
# a tag: a documented release nobody can check out is a release whose tree is unrecoverable, and
# the tag loop above cannot see it because it iterates tags, not rows. 2.8.90 shipped that way.
MISSING=0
while IFS= read -r row; do
    [ -n "$row" ] || continue
    if ! git rev-parse -q --verify "refs/tags/v$row" >/dev/null 2>&1; then
        MISSING=$((MISSING + 1))
        echo "audit: MISSING TAG v$row (documented in docs/releases.md)"
    fi
done < <(grep -oE '[0-9]+\.[0-9]+\.[0-9]+-myagent' docs/releases.md | sort -u)
if [ "$MISSING" -gt 0 ]; then FAILED=1; fi

echo "audit: $CHECKED compliant tag(s), $LEGACY pre-$CUTOFF legacy exception(s), $MISSING row(s) without a tag"
if [ "$FAILED" -ne 0 ]; then
    echo "release history audit FAILED - fix the tag/row/release-commit chain or re-tag" >&2
    exit 1
fi
echo "release history audit: OK"
