# Contributing

## Ground rules

- **Verified, not narrated.** A change is done when the gate ran and the output is quoted:
  `./gradlew :app:testFullDebugUnitTest` (+ the module suite you touched) and, for build changes,
  a build task. Do not claim "all green" without the command output.
- **One concern per change**; keep commits reviewable and tag them with the audit item they
  close (e.g. `(audit-2026-10-18 P1.1.4)`).
- **No fabricated data.** Never invent checksums, dates, provider capabilities or benchmark
  numbers. If a capability is missing, write a documented deviation with revisit conditions
  (see `docs/references/search-date-filters.md`, `model-download-integrity.md`).
- **Default deny.** Dangerous capabilities stay off until the user grants them; new tools
  must ship with a policy class, an approval test and a doc line.

## Build & test

```bash
# compile + unit tests (the main gate)
./gradlew :app:testFullDebugUnitTest

# touched module suites
./gradlew :ai:testDebugUnitTest :search:testDebugUnitTest :local-llm:testDebugUnitTest

# web UI typecheck (if web-ui/ changed)
cd web-ui && pnpm typecheck

# web UI mutation-error guard (no install needed; also runs in CI)
node web-ui/scripts/check-mutation-errors.mjs

# source-pin budget + skipped-test regression (also run by tools/verify.sh when node exists;
# see docs/references/gates.md for the exact lane mapping)
node tools/classify-source-pins.mjs --check docs/references/source-pin-ledger.json
node tools/check-skipped-tests.mjs --check docs/references/skipped-tests-baseline.json

# refresh the test-distribution baseline after a full suite run (coverage proxy, not line coverage)
node tools/test-distribution.mjs --write docs/references/test-distribution-baseline.md

# :ai line/branch coverage ratchet (also run by tools/verify.sh)
./gradlew :ai:jacocoTestReport
node tools/coverage-check.mjs --check docs/references/coverage-baseline.json

# local full lane (tests + assembleFullDebug + lint + security lane)
tools/verify.sh

# instrumented (emulator / nightly)
tools/verify-instrumented.sh --extended
```

Build toolchain: JDK 21, Gradle wrapper, Android SDK per `gradle.properties`. On Windows use
`gradlew.bat`.

## Tests

- Prefer **behavior tests** over source pins. A source pin is acceptable only for wiring
  that cannot be exercised on the JVM (build config, manifest, dependency direction); assert
  concrete call patterns and strip comments before matching.
- Every fix needs a pin that fails on the old behavior (or a documented reason why it cannot).
- Keep the test counts honest: a red XML is a failure even when Gradle's summary is noisy;
  check `app/build/test-results/testFullDebugUnitTest`.

## Comment markers

Round markers (`deep-20`, `Ten-lens`, `SOTA-…`) are archaeology, not documentation. Do not add
new ones; when touching a file, replace the marker with a link to the doc/issue that explains
the behavior. `CommentMarkerBudgetTest` fails when the marker count grows beyond the recorded
baseline — bumping it is a deliberate, reviewable edit, not a side effect.

## Documentation

User-visible behavior changes update the matching `docs/references/*.md` in the same commit.
If a claim in the docs is no longer true, fix the doc (the code is the source of truth).
Open work that is intentionally deferred belongs in the remediation plan with a revisit
condition, not in a comment promising it works.
