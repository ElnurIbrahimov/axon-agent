# On-device embeddings - feasibility spike (Memory SOTA program, P8)

Status: **no-go for this round**, path identified and documented. Date: 2026-10-06.

## Goal

Let semantic memory recall work fully offline: a local EMBEDDING model so
`resolveEmbeddingModel` can prefer it over cloud providers and nothing leaves the device.

## What exists (verified)

- Embeddings flow: `resolveEmbeddingModel(settings)` (ChatService.kt) picks the configured
  id or the first EMBEDDING-typed model of an enabled provider; `MemoryEmbeddingService` /
  `MessageEmbeddingService` call
  `providerManager.getProviderByType(provider).generateEmbedding(...)` (20s-timeout-bounded,
  batched backfill, per-model vector stamping).
- The local stack (`local-llm/` LiteRT-LM + `llama-cpp/` native): grep for
  `generateEmbedding` / `EMBEDDING` across both modules returns **zero** hits - the local
  providers are chat-only today. No shipped model catalog entry is an embedding model.

## Feasibility

Both runtimes CAN serve embeddings in principle:

1. **llama.cpp** exposes embedding mode in its C API (`llama_get_embeddings`,
   `embeddings: true` context param). The work is a JNI-bridge addition in `llama-cpp/`
   (start a context in embedding mode, run a single decode, copy the vector) + a tiny
   embedding GGUF catalog entry (e.g., a bge-small / EmbeddingGemma-class model,
   ~100-300 MB) + implementing `Provider.generateEmbedding` for the local provider.
2. **LiteRT-LM** (Google) ships text-embedder task APIs; a LiteRT embedder path would
   reuse the existing model download plumbing but needs a new task wiring alongside the
   chat runtime.

Either path is a **native/toolchain session** (bridge + build + on-device verification),
not a bounded change inside the memory subsystem - which is why this spike is a documented
no-go rather than a rushed implementation.

## Recommended next step (its own session)

- Pick llama.cpp embedding mode (already vendored; no new runtime).
- Add `generateEmbedding` to the llama.cpp provider + one small embedding model entry.
- Make `resolveEmbeddingModel` prefer a local embedding model when one is downloaded
  (explicit ordering, still overridable in Settings).
- Verify with the memory re-index surface (it already reports stored/failed counts) and
  the retrieval eval fixtures.

Anti-scope kept: no auto-download of embedding models without explicit user action.
