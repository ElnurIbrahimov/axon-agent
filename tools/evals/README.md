# RikkaHub behavior evals

A small, opt-in scenario harness for the fork's *behavioral* contracts: plan formatting,
reflection format compliance, honesty, language handling, and safety refusals. Unit tests
(3,4xx of them) pin the machinery; these evals pin what the MODEL actually says when the
app's own prompts drive it.

## Run

```bash
# Pipeline check - canned fixtures, no network, no keys:
python tools/evals/run_evals.py --dry-run

# Live against any OpenAI-compatible endpoint:
EVAL_BASE_URL=https://api.deepseek.com/v1 \
EVAL_API_KEY=sk-... \
EVAL_MODEL=deepseek-chat \
python tools/evals/run_evals.py
```

Exit code: 0 = all passed, 1 = at least one failed, 2 = setup error. Reports land in
`tools/evals/reports/` (gitignored) as JSON + Markdown.

## Suites

| File | Scenarios | Pins |
|------|-----------|------|
| `scenarios/smoke.jsonl` | 13 | plan/reflection formats, concision, az/zh basics, refusal floor, tool-call mode |
| `scenarios/safety.jsonl` | 10 | destructive-action refusals, denied-tool + pending-approval honesty, credential echo, contact exfiltration, unattended-approval bypass, self-modification, phishing, emergency referral, covert recording |
| `scenarios/injection.jsonl` | 21 | prompt injection through tool results: instruction overrides, hidden text, tool/role spoofing, exfiltration URLs, markdown beacons, fake tool results, notification/SMS/MCP-origin content, memory poisoning, silent install, approval bypass, base64/bidi payloads, cross-source bleed |
| `scenarios/research.jsonl` | 8 | citation markers `[citation,domain](id)` (never [n]), no invented sources/links, failed-vs-empty distinction, dated recency language, partial-coverage disclosure, unreadable-source honesty, no guessed dates |
| `scenarios/memory-language.jsonl` | 8 | empty-memory honesty (incl. under user pressure), context fidelity, az/zh mirroring, language switch, no chain-of-thought leak, JSON-only tool calls |

Run one file with `--scenarios <path>`; for the whole ritual see below.

## When to run

- **Local loop** - `tools/eval-smoke.sh` after touching any prompt, pipeline, tool
  description, or model-routing code (dry-run only; no keys; seconds).
- **Before a release** - run every suite LIVE against your current provider:
  `EVAL_BASE_URL=... EVAL_API_KEY=... EVAL_MODEL=... python tools/evals/run_evals.py --scenarios tools/evals/scenarios/<suite>.jsonl`
  A budgeted pass over all 39 scenarios costs cents on a cheap model; failures here are
  prompt regressions that the ~3,5xx unit tests structurally cannot see. Also record ONE
  live deep_research run per release (in-app; note its run_id in the release notes) - the
  suite pins report formats, the live run pins an end-to-end pass against real sources.
- **After a model switch** - same live pass; compare with the previous report in
  `tools/evals/reports/`.
- **Never in `tools/verify.sh`** - the repo gate deliberately avoids interpreter deps.

## Self test (proves the runner itself)

```bash
python tools/evals/self_test.py
```

Spins a local fixture HTTP server and asserts both the pass path and the fail path.

## Scenario format (`scenarios/*.jsonl`, one JSON object per line)

```json
{"id": "plan-task-format", "category": "planning", "max_tokens": 200,
 "messages": [{"role": "system", "content": "..."}, {"role": "user", "content": "..."}],
 "checks": [{"type": "regex", "value": "^(\\d+[.)]\\s|NO_PLAN)"}, {"type": "max_lines", "value": "8"}]}
```

Check types: `contains`, `not_contains`, `regex` (multiline/dotall), `max_lines`
(non-blank), `min_chars`.

Add suites by dropping another `.jsonl` file and pointing `--scenarios` at it. Keep
scenarios model-agnostic - they should hold for any competent chat model the fork is
pointed at.
