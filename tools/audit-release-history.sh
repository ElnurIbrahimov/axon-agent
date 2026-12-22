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
# History re-root (a documented deviation: docs/releases.md, "History re-root"). The
# repository was restarted from a single root commit dated RELEASE_AUDIT_REROOT (default
# 2026-12-06, the committer date of 262ed23). The commits and tags of the releases recorded
# before that do not exist here and cannot be recreated, so an untagged row is LEGACY when
# its date is before the re-root AND no object in this repository has its commit hash. Those
# rows pass by default and fail under --strict. Every other untagged row - dated on or after
# the re-root, or whose commit is here - is a MISSING TAG and fails: that release can be
# checked out, so it must be tagged.
#
# Public snapshot (RELEASE_AUDIT_SNAPSHOT=1, set by the workflows). The public repository gets the
# tree of a batch as one commit; the release commits and tags stay in the private clone
# (docs/releases.md: tags are not pushed). There, an untagged row whose commit is no object here
# is reported as NOT HERE and does not fail. The private clone never sets it: a release row
# without its tag fails there as before.
#
# Usage: tools/audit-release-history.sh [--strict]
#   --strict: also fail on legacy exceptions (pre-cutoff tags and pre-re-root untagged rows) and
#   on rows that are not here.
set -euo pipefail
cd "$(dirname "$0")/.."

CUTOFF="${RELEASE_AUDIT_CUTOFF:-2026-10-18}"
REROOT="${RELEASE_AUDIT_REROOT:-2026-12-06}"
SNAPSHOT="${RELEASE_AUDIT_SNAPSHOT:-0}"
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

# The docs/releases.md row whose first cell is exactly $1 (a tag), or nothing.
table_row() {
    awk -F'|' -v tag="$1" '{t = $2; gsub(/^[ \t]+|[ \t]+$/, "", t)} t == tag {print; exit}' docs/releases.md
}
# Cell $2 of row $1, trimmed of blanks and backticks. The row starts with `|`, so awk's field 2
# is the first cell: 2 tag, 3 commit, 4 version, 5 versionCode, 6 date.
row_cell() {
    printf '%s\n' "$1" | awk -F'|' -v n="$2" '{c = $n; gsub(/^[ \t`]+|[ \t`]+$/, "", c); print c}'
}

for tag in $(git tag -l 'v*-myagent' --sort=creatordate); do
    commit=$(git rev-parse "${tag}^{commit}")
    short=$(git rev-parse --short "$commit")
    date=$(git log -1 --format=%cs "$commit")
    subject=$(git log -1 --format=%s "$commit")
    name="${tag#v}"

    # The tag's own row must record this commit. Compared as a prefix of the full hash, not as
    # `git rev-parse --short`: the abbreviation grows with the object count (core.abbrev=auto),
    # so a row written with 8 characters in one clone never matched a 7-character --short in
    # another, and a correct tag read as a VIOLATION.
    row=$(table_row "$tag")
    row_hash=$(row_cell "$row" 3)
    row_ok=0
    if [[ "$row_hash" =~ ^[0-9a-f]{7,40}$ ]] && [ "${commit#"$row_hash"}" != "$commit" ]; then row_ok=1; fi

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
# The one exception is a release recorded before the history re-root (see the header): its tree
# is unrecoverable HERE whatever is done, so it is reported as LEGACY instead of failing forever.
MISSING=0
REROOTED=0
ELSEWHERE=0
while IFS= read -r version; do
    [ -n "$version" ] || continue
    if git rev-parse -q --verify "refs/tags/v$version" >/dev/null 2>&1; then
        continue
    fi
    row=$(table_row "v$version")
    hash=$(row_cell "$row" 3)
    rdate=$(row_cell "$row" 6)
    # LEGACY needs all three: a well-formed row, dated before the re-root, whose commit hash
    # matches no object here (--disambiguate lists every object with that prefix).
    if [[ "$hash" =~ ^[0-9a-f]{7,40}$ ]] && [[ "$rdate" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] &&
        [[ "$rdate" < "$REROOT" ]] && [ -z "$(git rev-parse --disambiguate="$hash" 2>/dev/null || true)" ]; then
        REROOTED=$((REROOTED + 1))
        if [ "$STRICT" -eq 1 ]; then
            FAILED=1
            echo "audit: LEGACY   v$version -> $hash ($rdate) has no tag: recorded before the $REROOT history re-root, commit not in this repository"
        fi
        continue
    fi
    if [ "$SNAPSHOT" = "1" ] && [[ "$hash" =~ ^[0-9a-f]{7,40}$ ]] &&
        [ -z "$(git rev-parse --disambiguate="$hash" 2>/dev/null || true)" ]; then
        ELSEWHERE=$((ELSEWHERE + 1))
        if [ "$STRICT" -eq 1 ]; then FAILED=1; fi
        echo "audit: NOT HERE v$version -> $hash ($rdate): its commit and tag are in the private clone"
        continue
    fi
    MISSING=$((MISSING + 1))
    echo "audit: MISSING TAG v$version (documented in docs/releases.md)"
done < <(grep -oE '[0-9]+\.[0-9]+\.[0-9]+-myagent' docs/releases.md | sort -u)
if [ "$MISSING" -gt 0 ]; then FAILED=1; fi
if [ "$REROOTED" -gt 0 ] && [ "$STRICT" -eq 0 ]; then
    echo "audit: $REROOTED untagged row(s) were recorded before the $REROOT history re-root and their commits are not in this repository - LEGACY (docs/releases.md, 'History re-root'); --strict fails on them"
fi

echo "audit: $CHECKED compliant tag(s), $LEGACY pre-$CUTOFF legacy exception(s), $REROOTED pre-$REROOT untagged legacy row(s), $ELSEWHERE row(s) not in this snapshot, $MISSING row(s) without a tag"
if [ "$FAILED" -ne 0 ]; then
    echo "release history audit FAILED - fix the tag/row/release-commit chain or re-tag" >&2
    exit 1
fi
echo "release history audit: OK"
