#!/usr/bin/env bash
# The repo's verification gate, checked in so a fresh clone has one.
#
# Lanes (improve-10 M54):
#   tools/verify.sh          - full lane: all module tests + debug build + lint + benchmark
#                              (release-like R8) + androidTest compile + JUnit-XML scan +
#                              skipped-test check. Run before every release tag.
#   tools/verify.sh --fast   - fast lane: all module tests + :app compile + the XML scan +
#                              skipped-test check. Use per fix commit; the full lane runs
#                              before tagging.
#   tools/verify.sh --lint   - lint lane: :app:lintFullDebug only, for the lint fix loop (run
#                              after a green fast/full lane).
#   tools/verify.sh --security - security lane (audit 2026-10-18 P0.7.8): the tool-policy
#                              matrix, approval defaults, AI-log redaction, incognito-scrub
#                              coverage, injection-prompt, browser-approval, fast-path and
#                              cancellation/budget tests. Fast fix loop for policy work.
#   tools/verify.sh --from-scratch - any lane, started cold: a `clean` row first and
#                              --no-build-cache on every Gradle call, so nothing is graded on an
#                              earlier run's outputs; later stages reuse what this run built (see
#                              GRADLE below).
#
# Every run is teed to .hermes/verify/<yyyyMMdd-HHmm>-<lane>.log and a per-stage timing
# summary is printed at the end (no stage may mask another). The XML scan and the skipped-test
# check grade the suite the tests stage ran, so the fast and full lanes always run them, as rows
# of their own; the lint and security lanes run no full suite and leave them out.
set -euo pipefail
cd "$(dirname "$0")/.."

LANE="full"
FROM_SCRATCH=0
SELF_TEST=0
for arg in "$@"; do
    case "$arg" in
        --fast) LANE="fast" ;;
        --lint) LANE="lint" ;;
        --security) LANE="security" ;;
        --from-scratch) FROM_SCRATCH=1 ;;
        # audit/2026-10-29 1.3 - the gate tests its own failure mechanism (see self_test_gate).
        --self-test) SELF_TEST=1 ;;
        *)
            echo "verify.sh: unknown argument: $arg" >&2
            echo "usage: tools/verify.sh [--fast|--lint|--security] [--from-scratch] [--self-test]" >&2
            exit 2
            ;;
    esac
done
# A release gate graded on outputs from an earlier run is not a gate, so --from-scratch starts
# cold: the `clean` stage deletes every project's build outputs before the first stage, and every
# Gradle call of the lane runs with --no-build-cache, so no task output is restored from an
# earlier run either (gradle.properties sets org.gradle.caching=true, and that cache outlives a
# run). Within the run, later stages reuse what earlier ones built: :app compiles once per
# variant, and the coverage stage's jacocoTestReport finds the tests stage's
# testFullDebugUnitTest up to date instead of running the :app suite again. This used to add
# --rerun-tasks to every call, which compiled :app about five times and ran its suite twice
# without grading anything fresher than this does.
GRADLE=(./gradlew)
if [ "$FROM_SCRATCH" -eq 1 ]; then GRADLE+=(--no-build-cache); fi

# A hung stage must fail loudly instead of running all evening: lint has hung for hours, and
# packageFullDebug once deadlocked inside apksig. Every Gradle call in every stage gets a
# wall-clock limit of VERIFY_GRADLE_TIMEOUT_MIN minutes (default 60; the slowest green stage on
# record is assemble+lint from scratch at 32 min). On a timeout the daemons are stopped too, so
# the hung build does not keep holding memory for the next stage. stdin is closed: the gate
# never answers a prompt, and a run without a terminal must not wait for one.
#
# Ctrl-C has to reach Gradle. GNU timeout normally moves itself and the command into a process
# group of their own, which a terminal's SIGINT never reaches, so it runs with --foreground (the
# command stays in this shell's group; on the limit it gets TERM, then KILL 60 s later). Only a
# real timeout is called one: timeout exits 124, or 137 when the KILL was needed, but 137 is also
# what an OOM-killed client returns and 124 could be the command's own code, so either counts
# only once the limit has actually elapsed. 130/137/143 before that are Ctrl-C, the OOM killer
# or a cancelled job, and are reported as such.
GRADLE_TIMEOUT_MIN="${VERIFY_GRADLE_TIMEOUT_MIN:-60}"

# A stopped build leaves no trace of what it was waiting on. The lint stage hung twice on CI
# for 40+ minutes after lintFullDebug had already finished (nightlies 47567947464 and
# 47576483516) and the kill erased the only evidence. So STALL_DUMP_LEAD seconds before a
# call's limit, every Gradle-related JVM (daemon, workers, Kotlin daemon) writes its heap
# summary and thread stacks into the log. The dump goes through jcmd from the JDK; without it
# the stall is only named.
STALL_DUMP_LEAD=120
dump_gradle_jvms() {
    local jcmd_bin="" listed
    if command -v jcmd >/dev/null 2>&1; then
        jcmd_bin=jcmd
    elif [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/jcmd" ]; then
        jcmd_bin="$JAVA_HOME/bin/jcmd"
    fi
    echo "verify.sh: STALL - './gradlew $*' is ${STALL_DUMP_LEAD} s from its ${GRADLE_TIMEOUT_MIN}-min limit; dumping the Gradle JVMs" >&2
    if [ -z "$jcmd_bin" ]; then
        echo "verify.sh: no jcmd (JDK) found - nothing to dump" >&2
        return 0
    fi
    listed=$("$jcmd_bin" -l 2>/dev/null | grep -E "GradleDaemon|GradleWorkerMain|KotlinCompileDaemon|GradleWrapperMain" || true)
    if [ -z "$listed" ]; then
        echo "verify.sh: jcmd lists no Gradle JVM" >&2
        return 0
    fi
    echo "$listed" | while read -r pid main _; do
        echo "===== verify.sh: JVM $pid $main" >&2
        "$jcmd_bin" "$pid" GC.heap_info 1>&2 2>/dev/null || true
        "$jcmd_bin" "$pid" Thread.print -l 1>&2 2>/dev/null || true
    done
    echo "===== verify.sh: end of JVM dump" >&2
}

# Starts the dump as a background job of this shell for a call whose limit leaves room for the
# lead (STALL_DUMPER holds its pid). It polls every 5 s, so stopping it leaves no long sleep behind.
STALL_DUMPER=""
start_stall_dump() {
    local limit=$1
    shift
    STALL_DUMPER=""
    if [ "$limit" -le $((STALL_DUMP_LEAD * 2)) ]; then
        return 0
    fi
    (
        start=$SECONDS
        while [ $((SECONDS - start)) -lt $((limit - STALL_DUMP_LEAD)) ]; do
            sleep 5
        done
        dump_gradle_jvms "$@"
    ) &
    STALL_DUMPER=$!
}

stop_stall_dump() {
    if [ -n "$STALL_DUMPER" ]; then
        kill "$STALL_DUMPER" 2>/dev/null || true
        wait "$STALL_DUMPER" 2>/dev/null || true
        STALL_DUMPER=""
    fi
}

gradle_run() {
    local st=0 fired=0
    local limit=$((GRADLE_TIMEOUT_MIN * 60))
    local t0=$SECONDS
    start_stall_dump "$limit" "$@"
    if timeout --version >/dev/null 2>&1; then
        timeout --foreground --kill-after=60 "$limit" "${GRADLE[@]}" "$@" </dev/null || st=$?
        if { [ "$st" -eq 124 ] || [ "$st" -eq 137 ]; } && [ "$limit" -gt 0 ] && [ $((SECONDS - t0)) -ge "$limit" ]; then
            fired=1
        fi
    else
        # No GNU timeout (stock macOS): Gradle runs as a background job next to a watchdog that
        # looks every 5 s and ends with the build. A background job of a non-interactive shell
        # ignores SIGINT, so an INT or TERM for this shell is forwarded to Gradle as TERM; the
        # watchdog leaves a marker when it is the one that stopped the build.
        local marker
        marker=$(mktemp "${TMPDIR:-/tmp}/verify-watchdog.XXXXXX")
        rm -f "$marker"
        "${GRADLE[@]}" "$@" </dev/null &
        local pid=$!
        (
            waited=0
            while kill -0 "$pid" 2>/dev/null; do
                if [ "$limit" -gt 0 ] && [ "$waited" -ge "$limit" ]; then
                    : > "$marker"
                    kill -TERM "$pid" 2>/dev/null || true
                    sleep 60
                    kill -KILL "$pid" 2>/dev/null || true
                    exit 0
                fi
                sleep 5
                waited=$((waited + 5))
            done
        ) >/dev/null 2>&1 &
        local watchdog=$!
        trap 'kill -TERM "$pid" 2>/dev/null || true' INT TERM
        while :; do
            st=0
            wait "$pid" || st=$?
            # A trapped signal makes wait return early (status > 128) while Gradle is still
            # shutting down; wait again for its own exit status.
            kill -0 "$pid" 2>/dev/null || break
        done
        trap - INT TERM
        kill "$watchdog" 2>/dev/null || true
        if [ -e "$marker" ]; then fired=1; fi
        rm -f "$marker"
    fi
    stop_stall_dump
    if [ "$fired" -eq 1 ]; then
        echo "verify.sh: TIMEOUT - './gradlew $*' was stopped after the ${GRADLE_TIMEOUT_MIN}-min limit (exit $st); stopping Gradle daemons" >&2
        ./gradlew --stop >/dev/null 2>&1 || true
    elif [ "$st" -gt 128 ]; then
        echo "verify.sh: './gradlew $*' ended on signal $((st - 128)) (exit $st) before the ${GRADLE_TIMEOUT_MIN}-min limit - not a timeout (Ctrl-C, a cancelled job or the OOM killer)" >&2
    fi
    return "$st"
}

mkdir -p .hermes/verify
SUFFIX=""
if [ "$FROM_SCRATCH" -eq 1 ]; then SUFFIX="-scratch"; fi
LOG=".hermes/verify/$(date +%Y%m%d-%H%M)-$LANE$SUFFIX.log"
if [ "$SELF_TEST" -eq 0 ]; then
    # The logger ignores SIGINT: it shares the terminal's process group, and a Ctrl-C that killed
    # it took every later line - the summary included - and failed the script's next write.
    exec > >(trap '' INT; exec tee "$LOG") 2>&1
    echo "verify.sh: lane=$LANE log=$LOG"
    # Which tree this log grades: tools/ff-my-agent.sh fast-forwards my-agent only to a branch
    # tip that a green fast/full log recorded here with tree=clean. Untracked scratch under
    # .hermes/ and build/ does not make a tree dirty.
    GATE_HEAD=$(git rev-parse HEAD 2>/dev/null || echo unknown)
    if [ -n "$(git status --porcelain --untracked-files=all 2>/dev/null | grep -Ev '^\?\? (\.hermes/|(.*/)?build/)' || true)" ]; then
        GATE_TREE=dirty
    else
        GATE_TREE=clean
    fi
    echo "verify.sh: head=$GATE_HEAD tree=$GATE_TREE"
fi

# Audit 2026-10-21 - the v2.8.89 from-scratch gate died with "Gradle build daemon disappeared
# unexpectedly" while the host had 1.3 GB free and two 4 GB daemons configured. A gate that
# cannot fit in RAM reports an infrastructure failure, not a product verdict, so refuse to
# start the expensive lane without headroom and name the number.
free_ram_mb() {
    case "$(uname -s)" in
        Linux)
            # WSL reports the VM's memory in /proc/meminfo, not the Windows host's. When the
            # gate runs under WSL the daemons still compete for host RAM, so ask Windows.
            if grep -qi microsoft /proc/version 2>/dev/null && command -v powershell.exe >/dev/null 2>&1; then
                powershell.exe -NoProfile -Command \
                    "[int]((Get-CimInstance Win32_OperatingSystem).FreePhysicalMemory / 1024)" \
                    2>/dev/null | tr -d '\r' || echo 0
            else
                awk '/^MemAvailable:/ {print int($2 / 1024)}' /proc/meminfo 2>/dev/null || echo 0
            fi
            ;;
        MINGW*|MSYS*|CYGWIN*)
            # FreePhysicalMemory is reported in KiB.
            powershell.exe -NoProfile -Command \
                "[int]((Get-CimInstance Win32_OperatingSystem).FreePhysicalMemory / 1024)" \
                2>/dev/null | tr -d '\r' || echo 0
            ;;
        *)
            # macOS has no cheap "available" figure; report unknown instead of a wrong one.
            echo 0
            ;;
    esac
}
if [ "$FROM_SCRATCH" -eq 1 ] && [ "$LANE" != "lint" ] && [ "$LANE" != "security" ]; then
    # audit/rooms P5 - the usual reason this preflight refuses to start is not another agent
    # building: it is the PREVIOUS gate's Gradle + Kotlin daemons still holding their 4 GB each.
    # The free figure then reads as "someone else is busy" while nothing is, and the run dies
    # before compiling a line. This cost two release attempts on 2.8.92. Stop the daemons first so
    # the measurement means what it says; the from-scratch lane wants a cold JVM anyway.
    ./gradlew --stop >/dev/null 2>&1 || true
    sleep 2
    FREE_RAM_MB=$(free_ram_mb || echo 0)
    if [ "${FREE_RAM_MB:-0}" -gt 0 ] && [ "$FREE_RAM_MB" -lt 3584 ]; then
        echo "verify.sh: FAIL - only ${FREE_RAM_MB} MiB free RAM; the from-scratch gate needs >= 3584 MiB" >&2
        echo "verify.sh: stopped this repo's Gradle daemons already - something else is holding memory" >&2
        echo "verify.sh: stop other builds/agents or free memory, then re-run. (Gradle 4 GB + Kotlin daemon 4 GB)" >&2
        exit 1
    fi
    echo "verify.sh: preflight free RAM ${FREE_RAM_MB:-unknown} MiB"
fi

STATUS=0
STAGE_NAMES=()
STAGE_STATUS=()
STAGE_SECS=()
# Ctrl-C (or an INT from a cancelled job) stops the gate: the Gradle call it reaches ends and its
# row says FAILED, no later stage starts, and the run exits 130 after the summary. Without this,
# each Ctrl-C only ended the current Gradle call and the next stage started another.
INTERRUPTED=0
trap 'INTERRUPTED=1' INT

# Runs one stage without letting set -e or a failing stage abort the script: every stage
# must run so the XML scan below stays reachable (ten-lens 2026-10-13 L15-04; still the
# promise this gate makes). The one exception is an interrupt: nothing new starts after it.
run_stage() {
    local name="$1"; shift
    [ "$INTERRUPTED" -eq 0 ] || return 0
    local t0 t1 st=0
    t0=$(date +%s)
    # audit/2026-10-29 1.1 - `if ! cmd` disables `set -e` for the WHOLE call, so a stage
    # built from several commands reported the status of its LAST command. The guards stage
    # was four checkers followed by an `echo`, which is how
    # "source-pin budget check failed" (log 20261028-2352 line 5355) shipped under
    # "guards ok 7s" (line 6121).
    # Measured: `if ! ( set -e; "$@" )` does NOT fix it - the errexit exemption applies to a
    # subshell run as part of a `!` condition too, so the function inside still ran to its
    # last command. The only shape that works is: switch errexit off for the caller's own
    # wait, let the subshell opt back in, then read the status.
    set +e
    ( set -e; "$@" )
    st=$?
    set -e
    t1=$(date +%s)
    STAGE_NAMES+=("$name")
    STAGE_STATUS+=("$st")
    STAGE_SECS+=("$((t1 - t0))")
    if [ "$st" -ne 0 ]; then STATUS=1; fi
    return 0
}

# audit/2026-10-29 1.3 - the gate must be able to fail. `run_stage` is the only thing that
# turns a stage's exit status into the summary, so it gets its own test: a passing stage must
# report ok, a failing one FAILED, and a stage whose FIRST command fails must FAILED even
# though its last command succeeds. That third case is the 2026-10-28 regression - the guards
# stage printed "source-pin budget check failed" and the summary still said "guards ok".
# Invoked by stage_guards (so every lane checks it) and directly with --self-test.
# A stage shaped like the one that hid the regression: several commands where the FIRST
# fails and the LAST succeeds. `bash -c 'false; echo ok'` would not do: that is a separate
# shell without errexit, so it exits 0 and tests nothing.
self_test_midfail_stage() {
    false
    echo "selftest: unreachable - errexit did not fire"
}

self_test_gate() {
    local bad=0
    # No `|| true` here: an `||` list exempts its non-final commands from errexit, and that
    # exemption would propagate into run_stage's subshell and make this test measure nothing
    # (measured - the first two versions of this harness both "failed" on fixed code).
    run_stage selftest_pass true
    run_stage selftest_fail false
    run_stage selftest_midfail self_test_midfail_stage
    [ "${STAGE_STATUS[0]:-1}" -eq 0 ] || { echo "gate-self-test: a passing stage was reported FAILED"; bad=1; }
    [ "${STAGE_STATUS[1]:-0}" -eq 1 ] || { echo "gate-self-test: a failing stage was reported ok"; bad=1; }
    [ "${STAGE_STATUS[2]:-0}" -eq 1 ] || { echo "gate-self-test: a stage that failed mid-way was reported ok (the 2026-10-28 regression)"; bad=1; }
    if [ "$bad" -eq 0 ]; then
        echo "gate-self-test: ok (3/3) - a stage failure cannot be masked"
    else
        echo "gate-self-test: FAILED - run_stage cannot report a failure; every lane is unverified"
    fi
    exit "$bad"
}

# `[ … ] && fn` - not `if [ … ]; then fn; fi`: a function called from an if-condition runs
# with errexit ignored for its whole body, which is exactly what this test must not inherit.
[ "$SELF_TEST" -eq 1 ] && self_test_gate

# --from-scratch only: the cold start every later stage builds on (see GRADLE above). A failed
# clean is a FAILED row, so the run cannot pass on whatever outputs were left behind.
stage_clean() {
    gradle_run clean --console=plain
}

stage_tests() {
    # audit/2026-10-29 9.1 - `--tests` is a command-line filter and Gradle does NOT track it as a
    # task input: after any manual filtered run ("just the room tests") the task is considered
    # UP-TO-DATE, and this stage then grades whatever XMLs are on disk - the filtered subset plus
    # stale files from an older full run - while reporting a full-suite test count. That is the
    # same class of lie the 2026-10-28 regression told through `run_stage`: a green stage that
    # verified a tree nobody ran. Clear the results first so a green `tests` stage always means
    # "the whole suite ran against this tree".
    rm -rf ./*/build/test-results
    # The foss flavor has no test sources of its own (app/src/foss holds only a manifest), so
    # testFossDebugUnitTest re-ran the same 5,700+ :app tests a second time. Coverage and the
    # skipped-test check already read the full flavor's results only.
    gradle_run test -x :app:testFossDebugUnitTest --continue --console=plain
}

# Audit 2026-10-18 P2.4.5 - measured line-coverage ratchet for :ai (pilot module). The
# report task reuses the unit-test exec data the tests stage just wrote. The check needs
# node; without it the stage reports a skip instead of pretending to pass.
stage_coverage() {
    gradle_run :ai:jacocoTestReport --console=plain
    # audit-2026-10-23 6.1 - and the module that actually holds the agent loop, the database and
    # the UI. Its report task reuses the exec data the tests stage just wrote, so this is report
    # generation rather than a second test run.
    gradle_run :app:jacocoTestReport --console=plain
    if command -v node >/dev/null 2>&1; then
        node tools/coverage-check.mjs --check docs/references/coverage-baseline.json
        node tools/coverage-check.mjs --module=app --check docs/references/coverage-baseline-app.json
    elif [ -n "${CI:-}" ]; then
        # audit/2026-10-29 1.2 - a CI run that silently skips a ratchet is worse than a red
        # one: the gate exists to be enforceable where nobody is watching.
        echo "coverage: node not found - refusing to skip the coverage ratchet on CI"
        return 1
    else
        echo "coverage: SKIPPED (node not found) - the coverage ratchets did NOT run"
    fi
}

stage_compile() {
    gradle_run :app:compileFullDebugKotlin --console=plain
}

# Audit 2026-10-21 (refinement pass) - checks that used to be CI-only or manual now run in
# the local fast/full lanes too, so "local verify == CI" is true instead of aspirational.
# Node is optional: an Android-only host prints a skip rather than pretending to pass.
stage_guards() {
    # audit/2026-10-29 1.3 - prove the mechanism before trusting its verdict.
    bash tools/verify.sh --self-test
    # S12 - the release signer pin: a wrongly signed APK must not pass tools/release.sh.
    bash tools/check-apk-signer.sh --self-test
    if ! command -v node >/dev/null 2>&1; then
        if [ -n "${CI:-}" ]; then
            echo "guards: node not found - refusing to skip the ratchets on CI"
            return 1
        fi
        echo "guards: SKIPPED (node not found) - source-pin ledger, silent-catch ledger, effect coverage and web typecheck did NOT run"
        return 0
    fi
    node tools/classify-source-pins.mjs --check docs/references/source-pin-ledger.json
    # audit-2026-10-23 6.5 - silent-failure ratchet: best-effort catches are fine, silently
    # SWALLOWING them is not. The count may only go down (see docs/references/silent-catch-ledger.json).
    node tools/check-silent-catch.mjs --check docs/references/silent-catch-ledger.json
    # A regex with a bare { or } passes every JVM test but fails on Android's ICU engine; a
    # top-level one fails its whole file at class load (deep research, 2026-11-08).
    node tools/check-android-regex.mjs --self-test
    node tools/check-android-regex.mjs
    # The web API reads every request body through BodyLimit.kt (no unbounded call.receive).
    node tools/check-web-bounded-receive.mjs --self-test
    node tools/check-web-bounded-receive.mjs
    # Native code looks up Kotlin callbacks by name (GetMethodID); R8 cannot see that, so each one
    # must be kept with its implementors, and the release smoke test never loads a model.
    node tools/check-jni-keep-rules.mjs --self-test
    node tools/check-jni-keep-rules.mjs
    # audit-2026-10-25 1.5 - mutating tools must declare an effect contract; the backlog may
    # only shrink, and an accounted tool that loses its contract fails (see
    # docs/references/effect-coverage-ledger.json). The self-test proves the matcher first.
    node tools/check-effect-coverage.mjs --self-test
    node tools/check-effect-coverage.mjs --check docs/references/effect-coverage-ledger.json
    node web-ui/scripts/check-mutation-errors.mjs
    if command -v pnpm >/dev/null 2>&1 && [ -d web-ui/node_modules ]; then
        (cd web-ui && pnpm typecheck && pnpm test)
    else
        echo "guards: web-ui typecheck + unit tests skipped (pnpm or web-ui/node_modules missing; run 'cd web-ui && pnpm install')"
    fi
}

stage_assemble_lint() {
    gradle_run :app:assembleFullDebug :app:lintFullDebug --console=plain
}

# deep-20 C34 - lint-only stage: the assemble+lint stage took ~11 minutes together, so
# the lint fix loop gets its own lane that runs the analyzer alone.
stage_lint() {
    gradle_run :app:lintFullDebug --console=plain
}

# Audit 2026-10-18 P0.7.8 - the security invariants landed as unit tests; this lane runs
# exactly them so policy work has a fast, honest fix loop (the full/fast lanes still run
# them as part of the whole suite).
stage_security() {
    gradle_run :app:testFullDebugUnitTest --console=plain \
        --tests "me.rerere.rikkahub.data.ai.tools.ToolPolicyMetadataTest" \
        --tests "me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaultsTest" \
        --tests "me.rerere.rikkahub.data.ai.tools.BrowserApprovalCoverageTest" \
        --tests "me.rerere.rikkahub.data.ai.AiLogRedactionTest" \
        --tests "me.rerere.rikkahub.data.ai.SystemPromptBuilderTest" \
        --tests "me.rerere.rikkahub.data.ai.tools.ToolResultProvenanceTest" \
        --tests "me.rerere.rikkahub.data.ai.memory.MemoryExtractorTest" \
        --tests "me.rerere.rikkahub.security.InjectionCorpusTest" \
        --tests "me.rerere.rikkahub.web.DeviceConfirmationGateTest" \
        --tests "me.rerere.rikkahub.web.DeviceConfirmationWiringTest" \
        --tests "me.rerere.rikkahub.data.preferences.ScreenPackageGrantTest" \
        --tests "me.rerere.rikkahub.web.WebAuthServerTest" \
        --tests "me.rerere.rikkahub.web.PairingCodesTest" \
        --tests "me.rerere.rikkahub.ui.components.message.CitationNormalizationTest" \
        --tests "me.rerere.rikkahub.data.sync.EphemeralScrubCoverageTest" \
        --tests "me.rerere.rikkahub.data.sync.PortableCredentialsTest" \
        --tests "me.rerere.rikkahub.skills.FastPathRouterTest" \
        --tests "me.rerere.rikkahub.data.ai.limits.TurnBudgetTest" \
        --tests "me.rerere.rikkahub.service.CancelledTurnOutcomeTest" \
        --tests "me.rerere.rikkahub.platform.PlatformHardeningTest" \
        --tests "me.rerere.rikkahub.data.ai.mcp.control.McpUrlGuardHeadlessTest" \
        --tests "me.rerere.rikkahub.data.ai.mcp.McpReadOnlyPolicyTest" \
        --tests "me.rerere.rikkahub.data.sync.BackupSecretsTest" \
        --tests "me.rerere.rikkahub.data.ai.ToolBudgetEnvelopeTest" \
        --tests "me.rerere.rikkahub.data.ai.ProviderRetryBudgetTest" \
        --tests "me.rerere.rikkahub.web.WebApiHardeningTest"
}

# The repo's most-repeated bug class is release-only R8 breakage (five past incidents
# recorded in app/src/main/keepRules/rikkahub.keep); the benchmark variant is the
# release-like minified build, so it belongs in the full lane (unsigned when local signing
# keys are absent; no device needed). The macrobenchmark module that drives it
# (:benchmark, a com.android.test module targeting :app) is assembled too, so it at least
# compiles: no other gate builds it. It picks :app's full flavor through
# missingDimensionStrategy("distribution", "full") in benchmark/build.gradle.kts.
stage_benchmark() {
    gradle_run :app:assembleFullBenchmark :benchmark:assembleBenchmark --console=plain
}

# Compile instrumented sources: `test` and assembleDebug never touch androidTest, so rot
# like the 2026-10-12 CronBoot/reconciler call-site breaks sat unnoticed until a manual
# connected run. Compile-only; no device required.
stage_androidtest_compile() {
    gradle_run :app:compileFullDebugAndroidTestKotlin :search:compileDebugAndroidTestKotlin \
        :common:compileDebugAndroidTestKotlin :speech:compileDebugAndroidTestKotlin \
        :workspace:compileDebugAndroidTestKotlin :document:compileDebugAndroidTestKotlin \
        :videogen:compileDebugAndroidTestKotlin :material3:compileDebugAndroidTestKotlin \
        :web:compileDebugAndroidTestKotlin :llama-cpp:compileDebugAndroidTestKotlin \
        :local-llm:compileDebugAndroidTestKotlin --console=plain
}

# Failure scan without external interpreters: any XML carrying failures/errors > 0.
# (The python version this replaced tripped over a Windows launcher shim on the maintainer's
# host - the gate must not depend on an interpreter resolving.) It is a summary row of its own:
# a red XML fails the gate even when every Gradle call exited 0, and the summary must say which.
stage_xml_scan() {
    local failed
    failed=$(grep -rEl 'failures="[1-9]|errors="[1-9]' --include='*.xml' */build/test-results 2>/dev/null | sort -u || true)
    if [ -n "$failed" ]; then
        echo "verify.sh: failing tests found:"
        echo "$failed"
        return 1
    fi
}

# Make host-gated skips visible instead of silent: several suites Assume()-skip on this
# host and the count must not drift unnoticed.
# Audit 2026-10-18 P2.4.3 - prefer the platform-aware baseline (windows vs posix) from
# tools/check-skipped-tests.mjs; the old single "118" default was 86 too lax on Linux CI.
# The checker's exit code says why it failed, and the verdict printed here says the same: a
# grown skip count, a run it could not grade and an unpinned baseline on CI have different
# fixes (this line used to say "baseline exceeded" for all of them).
SKIP_BASELINE_FILE="docs/references/skipped-tests-baseline.json"
stage_skipped_tests() {
    if ! command -v node >/dev/null 2>&1 || [ ! -f "$SKIP_BASELINE_FILE" ]; then
        skipped_tests_without_node
        return
    fi
    local st=0
    node tools/check-skipped-tests.mjs --check "$SKIP_BASELINE_FILE" || st=$?
    case "$st" in
        0) return 0 ;;
        1) echo "verify.sh: FAIL - skipped-test baseline exceeded (see above)" >&2 ;;
        3) echo "verify.sh: FAIL - skipped-test check could not grade this run: no baseline entry for this platform, or no test-result XML (see above)" >&2 ;;
        4) echo "verify.sh: FAIL - skipped-test baseline is not pinned for this platform, and CI never skips the ratchet (see above)" >&2 ;;
        *) echo "verify.sh: FAIL - skipped-test check exited $st (see above)" >&2 ;;
    esac
    return 1
}

# Fallback when node is unavailable: a growing skip count is silent coverage loss.
skipped_tests_without_node() {
    local suites skipped baseline="${SKIP_BASELINE:-118}"
    # `|| true`: with no XML every grep in the count fails, and under set -e + pipefail that
    # ended the check silently instead of saying why.
    suites=$(grep -rh '<testsuite ' --include='*.xml' */build/test-results 2>/dev/null || true)
    if [ -z "$suites" ]; then
        echo "verify.sh: FAIL - skipped-test check could not grade this run: no test-result XML (no node: legacy check)" >&2
        return 1
    fi
    skipped=$(printf '%s\n' "$suites" | grep -oE 'skipped="[0-9]+"' | grep -oE '[0-9]+' | awk '{s+=$1} END {print s+0}' || true)
    if [ -n "$skipped" ] && [ "$skipped" -gt 0 ]; then
        if [ "$skipped" -gt "$baseline" ]; then
            echo "verify.sh: FAIL - $skipped tests skipped, baseline is $baseline" >&2
            return 1
        fi
        echo "verify.sh: NOTE - $skipped tests skipped on this host (no node: legacy baseline)"
    fi
}

if [ "$FROM_SCRATCH" -eq 1 ]; then
    run_stage "clean" stage_clean
fi
if [ "$LANE" = "lint" ]; then
    run_stage "lint" stage_lint
elif [ "$LANE" = "security" ]; then
    run_stage "security" stage_security
else
run_stage "tests" stage_tests
run_stage "coverage" stage_coverage
run_stage "guards" stage_guards
run_stage "compile" stage_compile
if [ "$LANE" = "full" ]; then
    run_stage "assemble+lint" stage_assemble_lint
    run_stage "benchmark" stage_benchmark
    run_stage "androidTest-compile" stage_androidtest_compile
fi
# Mark, do not exit: the per-stage summary below is the whole point on a red run, and an exit
# here used to swallow it every time. run_stage marks STATUS and moves on.
run_stage "xml-scan" stage_xml_scan
run_stage "skipped-tests" stage_skipped_tests
fi
if [ "$LANE" = "lint" ] || [ "$LANE" = "security" ]; then
    # Grading whatever XML happens to be on disk failed a fresh tree ("no test-result XML found")
    # and could grade a stale run; the security lane's filtered tests fail their own stage.
    echo "verify.sh: xml-scan and skipped-tests not run - the $LANE lane runs no full test suite"
fi

echo ""
echo "verify.sh: stage summary (lane=$LANE)"
FAILED_ROWS=""
i=0
while [ "$i" -lt "${#STAGE_NAMES[@]}" ]; do
    if [ "${STAGE_STATUS[$i]}" -eq 0 ]; then
        st="ok"
    else
        st="FAILED"
        FAILED_ROWS="${FAILED_ROWS:+$FAILED_ROWS, }${STAGE_NAMES[$i]}"
    fi
    printf '  %-20s %-8s %ss\n' "${STAGE_NAMES[$i]}" "$st" "${STAGE_SECS[$i]}"
    i=$((i + 1))
done

if [ "$INTERRUPTED" -eq 1 ]; then
    echo "verify.sh: INTERRUPTED - stopped on Ctrl-C/INT; the stages after the last row did not run"
    exit 130
fi
if [ "$STATUS" -ne 0 ]; then
    # Every failure is a FAILED row above, build stage or not, so name them instead of blaming
    # "a build stage" (which this line did even when every build stage was ok).
    echo "verify.sh: a gate failed: ${FAILED_ROWS:-see above} (see above)"
    exit "$STATUS"
fi
echo "verify.sh: all gates green (0 test failures)"
