#!/usr/bin/env bash
# Fast-forwards my-agent (the branch the phone is built from) to a batch branch, but only when a
# green gate graded exactly that branch tip:
#
#   tools/ff-my-agent.sh <branch> [--log <path>]
#   tools/ff-my-agent.sh <branch> --ci <verify-fast run id> [--ci <verify-nightly run id>]
#   tools/ff-my-agent.sh --self-test
#
# It refuses unless a tools/verify.sh log (any *.log under .hermes/verify/ of the checkout this
# script lives in, or the one --log names, relative to that checkout or absolute) shows all of:
#   - lane=fast or lane=full (the lint and security lanes run no full suite);
#   - head=<the branch tip's full sha> and tree=clean (verify.sh records both at the start);
#   - "verify.sh: all gates green" as its last verify.sh line.
# Then it fast-forwards my-agent in the main checkout (FF_TARGET_REPO, default: the repository's
# main worktree, the first entry of `git worktree list`)
# to that sha with `git merge --ff-only`, and only if that checkout has my-agent checked out and
# no tracked change. Any refusal says why and exits 1; bad usage exits 2.
set -euo pipefail

CHECKOUT="${FF_CHECKOUT:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
TARGET_REPO="${FF_TARGET_REPO:-$(git -C "$CHECKOUT" worktree list --porcelain | sed -n '1s/^worktree //p')}"
TARGET_BRANCH="${FF_TARGET_BRANCH:-my-agent}"

usage() {
    echo "usage: tools/ff-my-agent.sh <branch> [--log <path> | --ci <run-id> ...] | --self-test" >&2
    exit 2
}

# Prints "ok" when log $1 may fast-forward to sha $2, else the reason it may not.
log_verdict() {
    local log="$1" sha="$2" lane headline head tree last
    [ -f "$log" ] || { echo "no such log"; return; }
    lane=$(grep -m1 '^verify\.sh: lane=' "$log" | sed -n 's/^verify\.sh: lane=\([a-z]*\).*/\1/p' || true)
    headline=$(grep -m1 '^verify\.sh: head=' "$log" | tr -d '\r' || true)
    head=$(sed -n 's/^verify\.sh: head=\([^ ]*\).*/\1/p' <<<"$headline")
    tree=$(sed -n 's/.* tree=\([a-z]*\).*/\1/p' <<<"$headline")
    last=$(grep '^verify\.sh: ' "$log" | tail -n 1 | tr -d '\r' || true)
    if [ -z "$head" ]; then
        echo "records no head (written before verify.sh recorded one)"
    elif [ "$head" != "$sha" ]; then
        echo "graded head $head, not the branch tip"
    elif [ "$lane" != "fast" ] && [ "$lane" != "full" ]; then
        echo "lane is '${lane:-none}', not fast or full"
    elif [ "$tree" != "clean" ]; then
        echo "graded a ${tree:-unrecorded} tree, not a clean one"
    elif [[ "$last" != "verify.sh: all gates green"* ]]; then
        echo "did not end green (last verdict: ${last:-none})"
    else
        echo "ok"
    fi
}

# CI evidence: the batch was published to the public repo as a commit carrying exactly the branch
# tip's tree (.hermes/fix-everything/publish-batch.sh), so a successful CI run on that commit graded
# the same files. Prints "ok" or the reason run $1 does not count for tree $2.
# The public repository the batches are published to (owner/name), e.g. from `gh repo view`.
CI_REPO="${FF_CI_REPO:-}"
ci_verdict() {
    local run="$1" tree="$2" json conclusion head_sha workflow ci_tree
    json=$(gh run view "$run" -R "$CI_REPO" --json conclusion,headSha,workflowName 2>/dev/null) || {
        echo "gh could not read run $run"; return; }
    conclusion=$(sed -n 's/.*"conclusion":"\([^"]*\)".*/\1/p' <<<"$json")
    head_sha=$(sed -n 's/.*"headSha":"\([^"]*\)".*/\1/p' <<<"$json")
    workflow=$(sed -n 's/.*"workflowName":"\([^"]*\)".*/\1/p' <<<"$json")
    ci_tree=$(gh api "repos/$CI_REPO/git/commits/$head_sha" --jq .tree.sha 2>/dev/null || true)
    if [ "$conclusion" != "success" ]; then
        echo "run $run ($workflow) concluded '${conclusion:-unknown}'"
    elif [ "$ci_tree" != "$tree" ]; then
        echo "run $run graded tree ${ci_tree:-unknown}, not the branch tip's $tree"
    else
        echo "ok $workflow"
    fi
}

ff_main() {
    local branch="" log_arg="" ci_runs=()
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --log) [ "$#" -ge 2 ] || usage; log_arg="$2"; shift 2 ;;
            --ci) [ "$#" -ge 2 ] || usage; ci_runs+=("$2"); shift 2 ;;
            -*) usage ;;
            *) [ -z "$branch" ] || usage; branch="$1"; shift ;;
        esac
    done
    [ -n "$branch" ] || usage
    cd "$CHECKOUT"

    local sha
    sha=$(git rev-parse --verify --quiet "$branch^{commit}" || true)
    if [ -z "$sha" ]; then
        echo "ff-my-agent: REFUSED - no branch or commit named '$branch'" >&2
        return 1
    fi

    if [ "${#ci_runs[@]}" -gt 0 ]; then
        # Every named run must be green on this exact tree, and one of them must be the fast lane
        # (the full suite + coverage ratchets); the nightly adds lint and the emulator lane.
        local tree run v fast_seen=""
        if [ -z "$CI_REPO" ]; then
            echo "ff-my-agent: REFUSED - set FF_CI_REPO=<owner/name> of the public repository for --ci" >&2
            return 1
        fi
        tree=$(git rev-parse "$branch^{tree}")
        for run in "${ci_runs[@]}"; do
            v=$(ci_verdict "$run" "$tree")
            case "$v" in
                ok*) [[ "$v" == *verify-fast* ]] && fast_seen=1 ;;
                *) echo "ff-my-agent: REFUSED - $v" >&2; return 1 ;;
            esac
        done
        if [ -z "$fast_seen" ]; then
            echo "ff-my-agent: REFUSED - none of the CI runs is verify-fast" >&2
            return 1
        fi
        echo "ff-my-agent: CI runs ${ci_runs[*]} graded $branch's tree $tree: green"
        ff_target "$sha" "$branch"
        return
    fi

    local logs=() log verdict found="" reasons=()
    if [ -n "$log_arg" ]; then
        logs=("$log_arg")
    else
        shopt -s nullglob
        logs=(.hermes/verify/*.log)
        shopt -u nullglob
    fi
    if [ "${#logs[@]}" -eq 0 ]; then
        echo "ff-my-agent: REFUSED - no gate log under $CHECKOUT/.hermes/verify/ (run tools/verify.sh --fast on $branch first)" >&2
        return 1
    fi
    for log in "${logs[@]}"; do
        verdict=$(log_verdict "$log" "$sha")
        if [ "$verdict" = "ok" ]; then found="$log"; break; fi
        reasons+=("$log: $verdict")
    done
    if [ -z "$found" ]; then
        echo "ff-my-agent: REFUSED - no green fast/full gate log for $branch at $sha on a clean tree" >&2
        # The logs that graded this sha say the most; with none of those, the newest three.
        local shown=0 r
        for r in "${reasons[@]}"; do
            case "$r" in
                *": graded head "* | *": records no head"*) ;;
                *) echo "  $r" >&2; shown=$((shown + 1)) ;;
            esac
        done
        if [ "$shown" -eq 0 ]; then
            echo "  none of the ${#logs[@]} logs graded $sha; the newest:" >&2
            local from=$(( ${#reasons[@]} > 3 ? ${#reasons[@]} - 3 : 0 ))
            for r in "${reasons[@]:$from}"; do echo "  $r" >&2; done
        fi
        return 1
    fi
    echo "ff-my-agent: $found graded $branch at $sha: green, clean tree"
    ff_target "$sha" "$branch"
}

# Fast-forwards the target checkout's branch to sha $1, refusing on any doubt.
ff_target() {
    local sha="$1" current
    current=$(git -C "$TARGET_REPO" symbolic-ref --quiet --short HEAD || true)
    if [ "$current" != "$TARGET_BRANCH" ]; then
        echo "ff-my-agent: REFUSED - $TARGET_REPO has '${current:-a detached HEAD}' checked out, not $TARGET_BRANCH" >&2
        return 1
    fi
    if [ -n "$(git -C "$TARGET_REPO" status --porcelain --untracked-files=no)" ]; then
        echo "ff-my-agent: REFUSED - $TARGET_REPO has tracked changes; commit or put them away first" >&2
        return 1
    fi
    if ! git -C "$TARGET_REPO" merge --ff-only "$sha"; then
        echo "ff-my-agent: REFUSED - $TARGET_BRANCH cannot fast-forward to $sha (it is not an ancestor)" >&2
        return 1
    fi
    echo "ff-my-agent: $TARGET_BRANCH is now $sha"
}

# Builds a throwaway repo in a temp dir and runs the script against fake logs there: every bad
# log must be refused, and the one good log must fast-forward the temp target, never a real one.
self_test() {
    local script tmp bad=0 tip old green
    script="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/$(basename "${BASH_SOURCE[0]}")"
    tmp=$(mktemp -d)
    if ! (
        set -e
        cd "$tmp"
        git init -q repo
        cd repo
        git config user.email selftest@example.invalid
        git config user.name selftest
        git config core.autocrlf false
        git checkout -q -b "$TARGET_BRANCH"
        echo one > f.txt && git add f.txt && git commit -qm one
        git branch batch
        git worktree add -q ../work batch
        cd ../work
        echo two > f.txt && git commit -qam two
    ) >/dev/null 2>&1; then
        echo "ff-self-test: could not build the temp repo"
        rm -rf "$tmp"
        return 1
    fi
    tip=$(git -C "$tmp/work" rev-parse batch)
    old=$(git -C "$tmp/repo" rev-parse "$TARGET_BRANCH")
    green="verify.sh: all gates green (0 test failures)"
    mkdir -p "$tmp/work/.hermes/verify"

    # run_case <name> <refuse|accept> [log lines...]
    run_case() {
        local name="$1" expect="$2" st=0 out want; shift 2
        rm -f "$tmp/work/.hermes/verify/"*.log
        if [ "$#" -gt 0 ]; then printf '%s\n' "$@" > "$tmp/work/.hermes/verify/$name.log"; fi
        out=$(FF_CHECKOUT="$tmp/work" FF_TARGET_REPO="$tmp/repo" bash "$script" batch 2>&1) || st=$?
        if [ "$expect" = refuse ] && [ "$st" -ne 1 ]; then
            echo "ff-self-test: '$name' was not refused (exit $st): $out"; bad=1
        elif [ "$expect" = accept ] && [ "$st" -ne 0 ]; then
            echo "ff-self-test: '$name' was refused (exit $st): $out"; bad=1
        fi
        if [ "$expect" = accept ]; then want="$tip"; else want="$old"; fi
        if [ "$(git -C "$tmp/repo" rev-parse "$TARGET_BRANCH")" != "$want" ]; then
            echo "ff-self-test: '$name' left $TARGET_BRANCH at the wrong commit"; bad=1
        fi
    }
    run_case no-log refuse
    run_case lint-lane refuse "verify.sh: lane=lint log=x" "verify.sh: head=$tip tree=clean" "$green"
    run_case other-head refuse "verify.sh: lane=fast log=x" "verify.sh: head=$old tree=clean" "$green"
    run_case no-head refuse "verify.sh: lane=fast log=x" "$green"
    run_case dirty-tree refuse "verify.sh: lane=full log=x" "verify.sh: head=$tip tree=dirty" "$green"
    run_case red refuse "verify.sh: lane=fast log=x" "verify.sh: head=$tip tree=clean" "$green" \
        "verify.sh: a gate failed: tests (see above)"
    run_case unfinished refuse "verify.sh: lane=fast log=x" "verify.sh: head=$tip tree=clean" "  tests ok 1s"
    # A good log still refuses while the target checkout has a tracked change.
    echo dirt >> "$tmp/repo/f.txt"
    run_case target-dirty refuse "verify.sh: lane=fast log=x" "verify.sh: head=$tip tree=clean" "$green"
    git -C "$tmp/repo" checkout -q -- f.txt
    run_case green accept "verify.sh: lane=full log=x" "verify.sh: head=$tip tree=clean" "$green" "fast-exit=0"
    git -C "$tmp/repo" worktree remove --force "$tmp/work" >/dev/null 2>&1 || true
    rm -rf "$tmp"
    if [ "$bad" -eq 0 ]; then
        echo "ff-self-test: ok (9/9) - only a green fast/full log of the exact tip on a clean tree fast-forwards"
    else
        echo "ff-self-test: FAILED"
    fi
    return "$bad"
}

if [ "${1:-}" = "--self-test" ]; then
    [ "$#" -eq 1 ] || usage
    self_test
    exit $?
fi
ff_main "$@"
