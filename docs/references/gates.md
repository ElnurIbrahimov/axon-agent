# Gates and verification scripts

**Audit reference:** 2026-10-21 refinement pass. This is the single place that says which
script proves what, and whether CI runs it. The older README table and the CONTRIBUTING
snippet are summaries of this file.

> **CI status (as of 2026-12-06).** The workflows run on GitHub Actions: `verify-fast.yml` on
> every push, pull request and manual dispatch; `verify-nightly.yml` on its schedule, on manual
> dispatch and on `v*-myagent` tag pushes. Scheduled runs take the workflow from the default
> branch, so until the branch with these fixes is merged, the scheduled nightlies still run the old
> workflow and fail at "Set up Android SDK".
>
> **Both lanes have been green end to end on `f112b7e`** (branch `ccr-0c0b1dfe-81q2n1`):
>
> - Fast lane, run 47593298413: `verify.sh: all gates green (0 test failures)` - 10,298 tests,
>   skipped 13/13, coverage ratchets ok (`:ai` 70.77 % lines, `:app` 21.1 %); the clean-clone job
>   built the debug and R8 benchmark APKs, and each ships `:workspace`'s `libtermux.so`; web UI
>   typecheck and mutation guard ok.
> - Nightly run 47593792995: the full gate from scratch, all ten stages green (`assemble+lint` in
>   1177 s with no error outside `app/lint-baseline.xml`, benchmark including `:benchmark`,
>   androidTest compile); the emulator job ran the 65 `:app` instrumented tests and
>   `:llama-cpp:connectedDebugAndroidTest`; eval smoke, the release-history audit and profile
>   liveness (warn-only: 12 stale profile classes) ran after the gate.
>
> Read the CI column as "the workflow that runs this". A green lane blocks a merge only once `main`
> requires its checks (it has no branch protection yet); until then, `tools/verify.sh` run locally
> before a merge or tag is the gate.

## Lanes

| Command | What it proves | Runs in CI |
|---|---|---|
| `tools/verify.sh` (full) | all module tests (the `:app` suite once, on the full flavor; foss has no test sources of its own) + `:ai` coverage ratchet + guard checks + `:app` compile + lint + benchmark (`:app:assembleFullBenchmark`, the release-like R8 build, plus `:benchmark:assembleBenchmark` so the macrobenchmark module compiles) + androidTest compile + JUnit XML scan + skipped-test check | nightly (as `--from-scratch`) |
| `tools/verify.sh --fast` | all module tests + coverage ratchet + guard checks + `:app` compile + XML scan + skipped-test check (no lint/benchmark/androidTest) | fast workflow |
| `tools/verify.sh --lint` | `:app:lintFullDebug` only, for the lint fix loop (no XML scan or skipped-test check: the lane runs no test suite) | — |
| `tools/verify.sh --security` | the 26-class security lane (tool policy, approvals, AI-log redaction, MCP guards, budgets); a failing test fails the stage itself, and the full-suite XML scan and skipped-test check do not run | — |
| `tools/verify.sh --from-scratch` | any lane above, started cold: a `clean` row first and `--no-build-cache` on every Gradle call, so nothing is graded on an earlier run's outputs while later stages reuse what this run built (the `:app` suite runs once, not again for coverage); required before a release tag. Full lane also refuses to start with < 3584 MiB free RAM (Gradle 4 GB + Kotlin daemon 4 GB) | nightly |
| `tools/release.sh` | release bump (versionName; versionCode only with `--bump-code`) → full gate → APK built with `-Prikkahub.requireReleaseSigning=true` → signer pin (`tools/check-apk-signer.sh`: exactly one signer, the release key's certificate SHA-256) → GPU library check (`tools/check-apk-native-libs.sh`) → annotated tag → history-row re-check | — (local only); the signer check's `--self-test` runs in every lane's guards |
| `tools/release-smoke.sh [--upgrade-from OLD.apk]` | the release APK's merged manifest still declares the vendor GPU libraries LiteRT opens (`tools/check-apk-native-libs.sh`, aapt2); the minified release build installs and launches on the emulator with no FATAL; `--upgrade-from` first installs and launches the old build, so every schema migration runs through the real production open path. Emulator only (refuses any other serial). Run before every phone install | — (local only) |
| `tools/verify-instrumented.sh [--boot <avd>] [--extended]` | reconciler + migration suite on a device/emulator (6 classes); `--extended` adds the other 14, so all 20 `:app` instrumented classes run (66 `@Test` methods), including `MessageRedoQueryTest` (the only check of the redo-count SQL) and `DocEngineDeviceTest` | nightly (emulator job) |

## Gate discipline: the installed branch is never red

`my-agent` is what the phone is built from, so nothing lands on it that a gate has not graded.
Each batch is committed on its own branch. Every `tools/verify.sh` log starts with
`verify.sh: lane=<lane> log=<path>` and then `verify.sh: head=<full sha> tree=clean|dirty`
(dirty: `git status --porcelain` lists something other than untracked files under `.hermes/` or
`build/`). `tools/ff-my-agent.sh <branch> [--log <path>]` fast-forwards `my-agent` in
the main checkout (the first entry of `git worktree list`) only when a log under `.hermes/verify/` (or the one `--log` names) is a fast
or full lane, recorded `head=` the branch tip and `tree=clean`, and ends with
`verify.sh: all gates green`; that checkout must have `my-agent` checked out with no tracked
change. Otherwise it prints why and exits 1. `tools/ff-my-agent.sh --self-test` runs it against
fake logs in a temporary repository.

CI counts too: a batch published to the public repo with `.hermes/fix-everything/publish-batch.sh`
is a commit whose tree is exactly the branch tip's tree, so
`tools/ff-my-agent.sh <branch> --ci <verify-fast run id> [--ci <verify-nightly run id>]` accepts
those runs instead of a local log: every named run must have concluded `success`, its head commit
must carry the same tree hash as the branch tip (checked with `gh`), and one of them must be
verify-fast. This keeps the laptop free while the runners grade the full suite.

## Checks inside the lanes

| Check | Wired into `verify.sh` | CI |
|---|---|---|
| `tools/classify-source-pins.mjs --check docs/references/source-pin-ledger.json` | `guards` stage (fast/full) | fast workflow (separate step) |
| `web-ui/scripts/check-mutation-errors.mjs` | `guards` stage (fast/full) | fast workflow (separate step) |
| `cd web-ui && pnpm typecheck` | `guards` stage when pnpm + `web-ui/node_modules` exist | fast workflow, `web-ui` job |
| `cd web-ui && pnpm test` (vitest unit tests in `web-ui/tests/`) | `guards` stage when pnpm + `web-ui/node_modules` exist, after the typecheck | fast workflow, `web-ui` job |
| `cd web-ui && pnpm exec oxlint app tests e2e` (fails on an error, lists warnings) | — | fast workflow, `web-ui` job |
| `cd web-ui && pnpm test:e2e` (Playwright flows in `web-ui/e2e/`, Chromium, built app on `vite preview` + `e2e/mock-server.mjs`) | — (run it by hand: needs `pnpm exec playwright install chromium` once) | nightly, `web-e2e` job |
| `node tools/check-jni-keep-rules.mjs [--self-test]` | `guards` stage (fast/full): every method `llama_jni.cpp` looks up by name (`GetMethodID`/`FindClass`) is declared in a Kotlin interface kept with `{ *; }` together with its implementors (or a class kept with `{ *; }`); overrides in anonymous implementors do not count; the self-test runs first | via `verify.sh` |
| `node tools/check-web-bounded-receive.mjs [--self-test]` | `guards` stage (fast/full): no `call.receive…` in the web server's routes (`app/.../web/`, `web/`) outside `receiveMultipart`; every request body goes through `BodyLimit.kt`'s bounded readers; the self-test runs first | fast workflow (separate step) |
| `node tools/check-android-regex.mjs [--self-test]` | `guards` stage (fast/full): literals passed to `Regex(…)`, `Pattern.compile(…)`, `.toRegex()` and string constants used by name; the self-test runs first | via `verify.sh` |
| `node tools/check-effect-coverage.mjs [--self-test] --check docs/references/effect-coverage-ledger.json` | `guards` stage (fast/full): every mutating tool carries an effect contract (or is listed as backlog/no-readback); a tool the ledger lists as accounted that loses its contract fails, and so does a contracted count below `minimumAccounted`; the self-test runs first | via `verify.sh` |
| `node tools/check-skipped-tests.mjs --check docs/references/skipped-tests-baseline.json` | the `skipped-tests` summary row, after the `xml-scan` row (fast/full only); platform-aware. Exit 1 = skips grew, 3 = the run cannot be graded (no baseline file, no entry for this platform, or no test-result XML), 4 = the platform's entry is unverified on CI; `verify.sh` prints a different verdict for each | via `verify.sh` |
| `node tools/coverage-check.mjs --check docs/references/coverage-baseline.json` | `coverage` stage (fast/full), `:ai` ratchet | via `verify.sh` |
| `tools/eval-smoke.sh` | — | nightly |
| `tools/check-profile-liveness.sh` | — | nightly (warn-only; `--strict` gates) |
| `tools/audit-release-history.sh` | — | nightly |
| `node tools/check-model-catalog.mjs [--self-test]` | — (needs the network, so run it by hand after editing `LlamaCppCatalog.kt`: every entry's file must exist at its pinned commit with the pinned size and LFS SHA-256, in a public, ungated repo; `--self-test` is offline) | — |
| `tools/dsh-harness-gate.mjs` | — | — (maintainer ops: DSH profile health, read-only) |
| `tools/prune-agent-artifacts.mjs` | — | — (maintainer ops; dry-run by default) |
| `tools/macrobench.sh`, `tools/startup_bench.sh` | — | — (device benchmarks) |

## Workflows

- `.github/workflows/verify-fast.yml` — `tools/verify.sh --fast`, then the web mutation guard
  and the source-pin budget as separate steps, then a clean-clone debug + benchmark assembly.
- `.github/workflows/verify-nightly.yml` — `tools/verify.sh --from-scratch`, baseline-profile
  liveness, offline eval smoke, release-history audit, gate-log artifact, plus the emulator
  instrumented lane and the web companion's Playwright flows (`web-e2e`).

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
