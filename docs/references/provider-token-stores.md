# Provider credential stores — the three shapes (dig 06 F-09/F-10)

Written during the Phase-7 provider round so the next reader does not have to re-derive it.

| Store | What it holds | Where | Notes |
|---|---|---|---|
| Settings `apiKey` | One or more API keys (whitespace/comma separated) for OpenAI / Claude / Google shapes | DataStore `providers` JSON array | Raw text; the multi-key field is split by `splitApiKeys`. Non-secret by design (user-visible field). |
| OAuth account repositories | Per-account access/refresh tokens + expiry | `CodexAccountRepository`, `GrokOAuthManager`, `GeminiAccountRepository` persistence | Per-provider, refreshable; accounts are NOT in the settings JSON. Gemini refresh now runs outside the account mutex (F-08). |
| `FailedKeyStore` | Hash-only "this key failed until T" marks | `cacheDir` JSON (+ in-memory) | Never stores raw key material; UI reads park status via `parkedUntil` (F-04). |

Consolidation notes (planned, not done): the three OAuth flows still roll their own
loopback servers (Grok is device-code and exempt); the `oauth/` module's
`OAuthLoopbackCallbackServer` is the target for Gemini/Codex once a live OAuth round-trip
can verify the swap. Balance/usage presets are per-seed `BalanceOption` triples; Vercel and
OpenCode endpoints could not be probed without funded keys (see
`provider-probes-2026-10-13.md`).
