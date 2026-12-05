# Codex subscription provider (ChatGPT login)

The `codex` provider authenticates with a **ChatGPT subscription** (Codex OAuth),
not an API key: tokens live in the Codex account store (`data/codex/CodexAccount*`)
and requests go to `https://chatgpt.com/backend-api/codex` with
`Authorization: Bearer <access token>` plus `ChatGPT-Account-Id`,
`OpenAI-Beta: responses=experimental`, `originator: codex_cli_rs`, and a
codex-shaped User-Agent.

## The model catalog is version-gated

`listModels` fetches `GET /backend-api/codex/models?client_version=<X>` and keeps
entries whose `visibility == "list"` (hidden entries are internal). The backend —
not the client — filters that response by each model's `minimal_client_version`
floor and also uses the advertised version to route requests. Live-verified
floors (2026-10-01):

| models                        | floor   |
|-------------------------------|---------|
| gpt-5.5                       | 0.124.0 |
| gpt-5.6-*                     | 0.144.0 |
| gpt-6-astra, gpt-6.1-sol      | 0.153.0 |
| gpt-6-sol, gpt-6-luna         | 0.155.0 |

Same account and token, two live probes of the same endpoint:

- `client_version=0.144.5` -> `gpt-5.6-sol, gpt-5.6-terra, gpt-5.6-luna, gpt-5.5`
- `client_version=0.159.2` -> the four GPT-6 models appear as well

**When newly released models do not show up, bump `CLIENT_VERSION` in
`CodexProvider.kt` to the current codex release** and rebuild. Check the current
release with `npm view @openai/codex version` or
https://github.com/openai/codex/releases. The same version rides the User-Agent;
without a codex-shaped UA the backend resolves slugs to unavailable internal
engines and returns `404 Model not found`.

The official CLI additionally caches its catalog (~5 minutes) in
`~/.codex/models_cache.json` and only trusts a cache whose recorded
`client_version` matches the running binary - a stale binary keeps showing its
old list even when the cache file is newer. Update the CLI, restart any running
`app-server` processes, or run `codex debug models` to print the live catalog.
