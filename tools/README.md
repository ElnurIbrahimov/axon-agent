# `tools/` — what each script is for

Gate lanes and CI mapping: [`docs/references/gates.md`](../docs/references/gates.md).

| Script | Kind | Run it when | CI |
|---|---|---|---|
| `verify.sh` | gate | before a tag (`--from-scratch`), per fix (`--fast`), lint loop (`--lint`), policy work (`--security`) | fast + nightly |
| `release.sh` | release | cutting a version (versionName bump, `--bump-code` for the code → gate → signed APK → signer pin → tag) | — |
| `check-apk-signer.sh` | check | an APK is signed by the release key and nobody else (pinned certificate SHA-256); `--self-test` proves the comparison offline | `--self-test` in every `verify.sh` lane |
| `verify-instrumented.sh` | device gate | reconciler/migration suite on an emulator (`--extended` for the full sweep) | nightly |
| `fetch-test-fixtures.sh` | test data | before the model androidTests: downloads the pinned test models (one GGUF per KV-cache type, checked by size and SHA-256); `--push` copies them to an emulator and refuses any other serial | nightly (emulator job) |
| `macrobench.sh` | device bench | macrobenchmark startup/scroll runs | — |
| `startup_bench.sh` | device bench | ad-hoc startup timing | — |
| `eval-smoke.sh` | gate | offline agent eval smoke (no keys) | nightly |
| `check-profile-liveness.sh` | gate | baseline-profile freshness (`--strict` to fail) | nightly (warn) |
| `audit-release-history.sh` | audit | release table/tag/signature consistency | nightly |
| `classify-source-pins.mjs` | guard | source-pin budget (`--write` to re-baseline deliberately, `--check` in the gate) | fast + `verify.sh` |
| `coverage-check.mjs` | guard | JaCoCo line/branch ratchet for `:ai` and `:app` (`--write` only after a reviewed change) | via `verify.sh` |
| `check-skipped-tests.mjs` | guard | platform-aware skipped-test regression (`--write` per platform) | via `verify.sh` |
| `browser-press-probe/` | check | after a change to the browser press check (`BrowserPressProbe.kt`): runs its page script on sample pages in headless desktop Chrome | — |
| `check-model-catalog.mjs` | check | after changing the llama.cpp catalog: each pinned entry's repo, revision, file, size and LFS SHA-256 against the HuggingFace API (needs the network; `--self-test` runs offline) | — (manual) |
| `test-distribution.mjs` | report | refresh the per-layer test-count proxy after a full suite run | — |
| `dsh-harness-gate.mjs` | ops | read-only health check of the maintainer's DSH profile (`--profile web [--strict] [--json]`) | — |
| `prune-agent-artifacts.mjs` | ops | retention for disposable agent artifacts (dry-run by default; `--apply` to delete) | — |
| `build-axon-bridge.sh` | build | after editing `axon-bridge/axon_bridge.c` or `vectors.inc`: rebuilds the Termux helper into `workspace/src/main/jniLibs/*/libaxonbridge.so` (NDK, static) and `SOURCES.sha256` | — (TermuxBridgeFramesTest checks it was run) |

## Notes

- Node-based guards are optional for Android-only hosts: `verify.sh` prints a skip when
  `node` is missing, CI always has it.
- `--from-scratch` refuses to start with < 3584 MiB free RAM because the Gradle (4 GB) and
  Kotlin (4 GB) daemons together need headroom; the preflight prints the measured value.
- `dsh-harness-gate.mjs` and `prune-agent-artifacts.mjs` are maintainer tooling for the
  agent harness around this repo, not part of the Android product gate. They are read-only /
  dry-run by default.
