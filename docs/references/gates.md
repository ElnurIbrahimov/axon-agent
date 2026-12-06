# Gates and verification scripts

**Audit reference:** 2026-10-21 refinement pass. This is the single place that says which
script proves what, and whether CI runs it. The older README table and the CONTRIBUTING
snippet are summaries of this file.

> **CI status (as of 2026-12-06).** The workflows run on GitHub Actions: `verify-fast.yml` on
> every push, pull request and manual dispatch; `verify-nightly.yml` on its schedule, on manual
> dispatch and on `v*-myagent` tag pushes. Scheduled runs take the workflow from the default
> branch, and `main` still had the old Android SDK setup on 2026-12-05, so the scheduled nightlies
> failed at "Set up Android SDK". **No gate lane is green end to end yet:**
>
> - Fast lane, run 47583097200 (`5e7d2fc`): red. The `tests` stage reported
>   `9015 tests completed, 2 failed, 13 skipped` (an `IdeasVMTest` wait timed out, and
>   `ConnectProviderKeyMaskTest` failed on an exception an earlier test's coroutine leaked), and
>   the `coverage` stage's re-run of the `:app` suite failed once more, then a test JVM exited on
>   `OutOfMemoryError` after 8442 tests. The clean-clone assembly (debug and the R8 benchmark
>   build) and the web UI checks passed. Changes aimed at all three follow it on the branch: the
>   test's own dispatcher, a fresh test JVM every 100 classes, and the leaked exception printed.
> - Nightly run 47576483516 (`aebc00f`): the instrumented emulator job passed (job
>   145852420818). In the full gate, `tests` and `coverage` were red (`TelegramOwnerOnlyTest`,
>   `WorkspaceDownloadMountTest` and `OthersTurnPromptTest` passed in the later fast run above;
>   `IdeasVMTest` and `ConnectProviderKeyMaskTest` failed there again), and lint passed with no error outside `app/lint-baseline.xml` (`Lint found 41 hints
>   (and 594 errors and 10 hints filtered by baseline lint-baseline.xml)`), but the
>   `assemble+lint` call then stalled after `lintFullDebug` until its 60-minute limit, as it did in
>   run 47567947464 after lint's 3 `Aligned16KB` errors there. `benchmark` (R8) passed. The steps
>   after the gate (profile liveness, eval smoke, release-history audit) ran only after a green
>   gate then; they now run every night (`!cancelled()`).
>
> Read the CI column as "the workflow that runs this". A check is enforced by CI only from the
> first green run of that workflow; until then, `tools/verify.sh` run locally is the gate.

## Lanes

| Command | What it proves | Runs in CI |
|---|---|---|
| `tools/verify.sh` (full) | all module tests (the `:app` suite once, on the full flavor; foss has no test sources of its own) + `:ai` coverage ratchet + guard checks + `:app` compile + lint + benchmark (`:app:assembleFullBenchmark`, the release-like R8 build, plus `:benchmark:assembleBenchmark` so the macrobenchmark module compiles) + androidTest compile + JUnit XML scan + skipped-test check | nightly (as `--from-scratch`) |
| `tools/verify.sh --fast` | all module tests + coverage ratchet + guard checks + `:app` compile + XML scan + skipped-test check (no lint/benchmark/androidTest) | fast workflow |
| `tools/verify.sh --lint` | `:app:lintFullDebug` only, for the lint fix loop (no XML scan or skipped-test check: the lane runs no test suite) | — |
| `tools/verify.sh --security` | the 26-class security lane (tool policy, approvals, AI-log redaction, MCP guards, budgets); a failing test fails the stage itself, and the full-suite XML scan and skipped-test check do not run | — |
| `tools/verify.sh --from-scratch` | any lane above, started cold: a `clean` row first and `--no-build-cache` on every Gradle call, so nothing is graded on an earlier run's outputs while later stages reuse what this run built (the `:app` suite runs once, not again for coverage); required before a release tag. Full lane also refuses to start with < 3584 MiB free RAM (Gradle 4 GB + Kotlin daemon 4 GB) | nightly |
| `tools/release.sh` | release bump → full gate → signed APK → `apksigner` → annotated tag → history-row re-check | — (local only) |
| `tools/release-smoke.sh [--upgrade-from OLD.apk]` | the minified release build installs and launches on the emulator with no FATAL; `--upgrade-from` first installs and launches the old build, so every schema migration runs through the real production open path. Emulator only (refuses any other serial). Run before every phone install | — (local only) |
| `tools/verify-instrumented.sh [--boot <avd>] [--extended]` | reconciler + migration suite on a device/emulator (6 classes); `--extended` adds the other 14, so all 20 `:app` instrumented classes run (65 `@Test` methods), including `MessageRedoQueryTest` (the only check of the redo-count SQL) and `DocEngineDeviceTest` | nightly (emulator job) |

## Checks inside the lanes

| Check | Wired into `verify.sh` | CI |
|---|---|---|
| `tools/classify-source-pins.mjs --check docs/references/source-pin-ledger.json` | `guards` stage (fast/full) | fast workflow (separate step) |
| `web-ui/scripts/check-mutation-errors.mjs` | `guards` stage (fast/full) | fast workflow (separate step) |
| `cd web-ui && pnpm typecheck` | `guards` stage when pnpm + `web-ui/node_modules` exist | fast workflow, `web-ui` job |
| `node tools/check-android-regex.mjs [--self-test]` | `guards` stage (fast/full): literals passed to `Regex(…)`, `Pattern.compile(…)`, `.toRegex()` and string constants used by name; the self-test runs first | via `verify.sh` |
| `node tools/check-effect-coverage.mjs [--self-test] --check docs/references/effect-coverage-ledger.json` | `guards` stage (fast/full): every mutating tool carries an effect contract (or is listed as backlog/no-readback); a tool the ledger lists as accounted that loses its contract fails, and so does a contracted count below `minimumAccounted`; the self-test runs first | via `verify.sh` |
| `node tools/check-skipped-tests.mjs --check docs/references/skipped-tests-baseline.json` | the `skipped-tests` summary row, after the `xml-scan` row (fast/full only); platform-aware. Exit 1 = skips grew, 3 = the run cannot be graded (no baseline file, no entry for this platform, or no test-result XML), 4 = the platform's entry is unverified on CI; `verify.sh` prints a different verdict for each | via `verify.sh` |
| `node tools/coverage-check.mjs --check docs/references/coverage-baseline.json` | `coverage` stage (fast/full), `:ai` ratchet | via `verify.sh` |
| `tools/eval-smoke.sh` | — | nightly |
| `tools/check-profile-liveness.sh` | — | nightly (warn-only; `--strict` gates) |
| `tools/audit-release-history.sh` | — | nightly |
| `tools/dsh-harness-gate.mjs` | — | — (maintainer ops: DSH profile health, read-only) |
| `tools/prune-agent-artifacts.mjs` | — | — (maintainer ops; dry-run by default) |
| `tools/macrobench.sh`, `tools/startup_bench.sh` | — | — (device benchmarks) |

## Workflows

- `.github/workflows/verify-fast.yml` — `tools/verify.sh --fast`, then the web mutation guard
  and the source-pin budget as separate steps, then a clean-clone debug + benchmark assembly.
- `.github/workflows/verify-nightly.yml` — `tools/verify.sh --from-scratch`, baseline-profile
  liveness, offline eval smoke, release-history audit, gate-log artifact, plus the emulator
  instrumented lane.

## Host prerequisites

- JDK 21 (`JAVA_HOME` or on `PATH`). `verify.sh` itself does not set it.
- Node is optional for the Android lanes: the guard stage prints a skip when node is absent.
  CI always has it.
- `pnpm` + `web-ui/node_modules` are optional locally; without them the web typecheck step
  prints a skip and the Android gate still runs. CI installs them in its own job.
- The full `--from-scratch` lane needs >= 3.5 GiB free RAM; the preflight prints the measured
  number and aborts with an infrastructure error instead of letting Gradle die mid-build.
- Every Gradle call in every lane is capped at `VERIFY_GRADLE_TIMEOUT_MIN` minutes (default 60).
  A call that runs past it is stopped, prints `verify.sh: TIMEOUT`, stops the Gradle daemons and
  fails its stage. Only a call that reached the limit is called a timeout: one that ends on a
  signal before it (exit 130/137/143 - Ctrl-C, the OOM killer, a cancelled job) says that instead.
  Ctrl-C reaches Gradle (`timeout --foreground`; without GNU timeout the watchdog forwards INT/TERM
  to Gradle), and the run stops after the summary with exit 130 instead of starting the next
  stage. The JaCoCo reports write XML only (the ratchet reads nothing else).

## Known deviations (do not “fix” by weakening)

- Lint is pinned through `app/lint-baseline.xml`; a new lint error fails the gate, baseline
  entries stay visible.
- Two modules carry a JaCoCo ratchet: `:ai` (`coverage-baseline.json`) and `:app`
  (`coverage-baseline-app.json`, added audit-2026-10-23 6.1 - it holds the agent loop, the
  database and the UI). warnings-as-errors covers `:ai` + `:common` test compilation; the
  remaining libraries rely on behavior tests + the source-pin budget.
- `MigrationChainTest` runs only in the nightly emulator lane.
- Release history: the repository was re-rooted on 2026-12-06, so the 94 releases recorded in
  `docs/releases.md` before that have no commit or tag here. `tools/audit-release-history.sh`
  reports those untagged rows as LEGACY (pass; `--strict` fails on them) and still fails on a
  tag that breaks the rules and on any untagged release cut after the re-root. Revisit when the
  old history is published into this repository (`docs/releases.md`, "History re-root").
