# Reference docs index

Every document under `docs/references/`. `DocDriftTest` fails if a file is missing from this
index (or a link points at a file that no longer exists), so add the line with the doc.

## Agent loop, tools, runs

- [chat-generation-pipeline.md](chat-generation-pipeline.md) — from a sent message to the finished reply: one turn's steps (`service/chat/turn`), what happens after the stream (`TurnNext`), and `GenerationLoop`'s `TurnRun`.
- [generation-loop-internals.md](generation-loop-internals.md) — cross-provider fallback, parallel tool batches, cache-friendly placeholders, re-entries into a reply.
- [agent-module-extraction.md](agent-module-extraction.md) — the `:agent` extraction plan and port map; parked since 2026-12-07 (why, and what stays).
- [context-auto-compaction-guide.md](context-auto-compaction-guide.md) — automatic context compaction.
- [tool-search.md](tool-search.md) — deferred tool loading / tool search.
- [crew.md](crew.md) — a lead, its crew members (each an assistant in the hidden "Crew members" group) and crew chats: the seat and member records and their migration, helpers (one approval for a parallel crew with a single join, caps, `@mention` consent, the live card, read-only transcripts, retention, safety), who answers in a crew chat (hard rules, router, the in-turn round, `room_pass`, the kept extras, talk-only and work mode), and crew tasks.
- [tool-surface.md](tool-surface.md) — tool naming scheme, per-family disambiguation, the tool budget, and one line for every tool.
- [termux.md](termux.md) — running commands in Termux: approvals, grants, process groups and Stop, output, files, sessions and setup.
- [termux-bridge.md](termux-bridge.md) — the optional fast bridge: the axon-bridge helper in Termux, its start, mutual-HMAC wire, runs and fallback.
- [skills-catalog.md](skills-catalog.md) — built-in skill catalog.
- [deep-research.md](deep-research.md) — the research loop.
- [run-center.md](run-center.md) — run center states and cancel preconditions.
- [ui-layout.md](ui-layout.md) — where things live in the UI: one-answer step folding, the chat options sheet, sidebar grid, settings groups, page chrome.
- [live-updates.md](live-updates.md) — live update notifications.
- [forge.md](forge.md) — the Forge surface.

## Providers, models, media

- [model-metadata.md](model-metadata.md) — model metadata and capabilities.
- [model-download-integrity.md](model-download-integrity.md) — download rails, curated SHA-256, TOFU fallback.
- [provider-token-stores.md](provider-token-stores.md) — per-provider token storage.
- [provider-probes-2026-10-13.md](provider-probes-2026-10-13.md) — dated provider capability probe snapshot.
- [codex-subscription.md](codex-subscription.md) — Codex subscription provider.
- [local-embeddings-spike.md](local-embeddings-spike.md) — on-device embeddings spike.
- [native-deps.md](native-deps.md) — the llama.cpp and Material Color Utilities submodule pins, how to bump them, the ggml backend-loading contract, and the prebuilt PRoot binaries.
- [media-generation.md](media-generation.md) — image/video generation surfaces.
- [artifacts.md](artifacts.md) — artifact storage and gallery.
- [evals.md](evals.md) — the eval pipeline and what stays manual.
- [cost-analytics.md](cost-analytics.md) — token/cost accounting.
- [mcp-observability.md](mcp-observability.md) — MCP connection observability.

## Memory, search, companion

- [semantic-memory.md](semantic-memory.md) — memory recall/ranking/pinning.
- [memory-model.md](memory-model.md) — beliefs: where a memory came from, evidence, confidence words, what the model sees, reconsolidation and re-tests.
- [search-everything.md](search-everything.md) — the search stack overview.
- [search-reliability.md](search-reliability.md) — per-engine gating and retries.
- [search-date-filters.md](search-date-filters.md) — the documented date-filter deviation.
- [chat-engine-test-rig.md](chat-engine-test-rig.md) — how to run the real ChatService in a JVM test (scripted model that can pause, approvals, stop, edit mid-reply).
- [generation-loop-test-harness.md](generation-loop-test-harness.md) — how to drive the generation loop in a JVM test: the harness, its knobs and the loop tests built on it.
- [research-digests.md](research-digests.md) — research digest rendering.
- [research-evals.md](research-evals.md) — the research test bench and its results.
- [memory-evals.md](memory-evals.md) — the memory exam and the live life-changes eval.
- [rooms-evals.md](rooms-evals.md) — the opt-in room quality bench: one agent vs a blind round vs the in-turn round vs a mixed-model room, judged by another family.
- [daily-brief.md](daily-brief.md) — the daily brief flow.
- [assist.md](assist.md) — assist mode.
- [companion.md](companion.md) — per-assistant continuity (days, turns, milestones) and the Companion page.

## Security and privacy

- [threat-model.md](threat-model.md) — assets, adversaries, trust boundaries and non-goals.
- [security-hardening.md](security-hardening.md) — policy defaults, untrusted-content framing.
- [local-hardening-notes.md](local-hardening-notes.md) — local data/credential hardening notes.
- [distribution-and-permissions.md](distribution-and-permissions.md) — `full` vs `foss` distribution and permissions.
- [backup-browser.md](backup-browser.md) — restore browser and automatic snapshots.
- [backup-secrets-portability.md](backup-secrets-portability.md) — what survives a cross-device restore.
- [approval-suggestions.md](approval-suggestions.md) — approval suggestion policy.

## Testing, gates, performance

- [gates.md](gates.md) — the single gate/CI mapping.
- [dependency-verification.md](dependency-verification.md) — `gradle/verification-metadata.xml`: how to regenerate it, the AAPT2 platform jars, what it does not cover.
- [coverage-baseline.md](coverage-baseline.md) — `:ai` JaCoCo numbers and the AGP 9 recipe.
- [test-distribution-baseline.md](test-distribution-baseline.md) — per-layer test-count proxy.
- [source-pin-ledger.md](source-pin-ledger.md) — source-pin classification, budget and retirement policy.
- [robolectric-pilot.md](robolectric-pilot.md) — JVM Android-runtime tests and their pitfalls.
- [phone-course.md](phone-course.md) — the reversible phone tasks that measure the phone agent, and the AxonTurnStats line.
- [startup-baseline.md](startup-baseline.md) — startup budgets and baseline profile.

## Web companion

- [web-companion.md](web-companion.md) — the phone-served PWA, SSE, auth and TLS posture.
