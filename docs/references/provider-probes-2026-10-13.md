# Provider probes (2026-10-13, pre-C7)

Measured before the Phase-7 provider work. Only what could actually be probed is recorded;
"not probed" rows list the exact reason so a later run can fill them.

| Probe | Method | Result |
|-------|--------|--------|
| MiniMax thinking dialect (classic `budget_tokens`) | POST https://api.minimax.io/anthropic/v1/messages, `thinking:{type:enabled,budget_tokens:1024}` | HTTP 402 `insufficient_balance_error` (Anthropic-shaped envelope). Auth VALID; balance blocks inference, so the parameter-validation shape could not be reached. |
| MiniMax thinking dialect (adaptive) | same, `thinking:{type:adaptive}` + `output_config` | HTTP 402 identical. Inconclusive by balance, NOT by dialect. |
| OpenCode Zen model catalog | GET https://opencode.ai/zen/v1/models (Bearer) | HTTP 200, live list (e.g. big-pickle, ling-3.1-flash-free, ...). Zen catalog confirmed reachable with the stored key. |
| OpenCode usage endpoint | GET /api/user/usage and /api/usage (Bearer) | HTTP 404 (web app HTML). The usage surface is not at those paths; OpenCode CLI remains the known reader. |
| OpenAI `xhigh`/`max` rejection shape | — | NOT PROBED: no OpenAI API key is configured on this device (a ChatGPT subscription token authenticates against chatgpt.com/backend-api/codex, not api.openai.com). |
| Vercel AI gateway /credits | — | NOT PROBED: no Vercel key configured. |

Consequences for C7.2: the per-host dialect split stays justified by the built-in defaults
comment (MiniMax seeded on the Anthropic-compat endpoint with classic `budget_tokens`) and
by the models.dev/Anthropic docs; the 402 balance gate only means the LIVE rejection shape
needs a funded key to record. This note is the checklist artifact for that follow-up.
