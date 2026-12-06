# Behavior evals

Two layers, on purpose:

## 1. In-gate machinery evals (JUnit)

`app/src/test/java/me/rerere/rikkahub/eval/AgentMachineryEvalTest.kt` runs canned model
outputs (collected from real sessions) through the round's parsers - planner, reflection,
sentence streamer. These run in the normal test suite: deterministic, no network. They pin
that the MACHINERY survives real-world model output shapes (fences, CJK, NO_PLAN forms,
GiveUp/Guidance variants).

## 2. Opt-in live quality runner (`tools/evals/`)

`python tools/evals/run_evals.py` runs a JSONL scenario suite against any
OpenAI-compatible endpoint and checks programmatic assertions (contains / not_contains /
regex / max_lines / min_chars). It measures what the MODEL actually says under the fork's
own prompt contracts (plan formatting, reflection format compliance, honesty, language
handling, safety refusals).

- `--dry-run` (default fixtures) validates the pipeline with no network or keys.
- `python tools/evals/self_test.py` proves the runner end-to-end (pass path, fail path,
  report files) against a local fixture server - also usable in CI without model access.
- Live runs read `EVAL_BASE_URL` / `EVAL_API_KEY` / `EVAL_MODEL` (or flags); reports land
  in `tools/evals/reports/` (gitignored).

## CI

`tools/eval-smoke.sh` (self-test + `run_evals.py --dry-run`) is a step of the **nightly full
lane** (`verify-nightly.yml`) that runs after the gate whatever its result, so a broken
runner/fixture pipeline turns the nightly red without needing a provider key
([gates.md](gates.md) has that lane's CI status). Live quality suites are still run manually before a release
(they cost tokens and need a model); the weekly full/safety cadence is tracked in the
remediation plan rather than promised here.

When changing planner/reflection prompts or output parsing, extend the scenario suite
and the machinery batteries together - the pair is what keeps prompt changes honest.
