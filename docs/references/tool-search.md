# Deferred tool loading (tool search)

Opt-in per assistant: **Assistant settings → Local tools → "Deferred tool loading"**.

## Why

With 80+ tools registered, every request used to ship every tool schema the assistant
could see. Most turns use zero or one tool. Deferred loading presents a small, stable
core (plus a `tool_search` meta-tool) and activates the rest on demand.

## How it works

Presentation-only: the model's *visible* tool list changes, execution does not.

- Core tools stay visible: a curated everyday set (`ToolExposure.CORE_TOOL_NAMES`, ~21 names); device-effect tools and the long tail stay hidden until searched or called.
- **`tool_search`** takes a query, scores the hidden tools (name, description and argument
  names; case and accents folded, words of any script kept, nothing translated), activates the
  best matches (cap 40 active), and returns a one-line roster of what was just enabled. At the
  cap it puts away the least recently used tools (listed as `put_away`) instead of activating
  nothing.
- Tools that were **called but not yet executed** are never hidden — a pending approval
  stays resolvable, and `tool_search` itself is always available.
- The toggle is ON by default (`Assistant.toolSearchEnabled = true`, plus the owner-round
  migration); off sends the full assembled tool list.
- Activations persist through the conversation itself (F5, 2026-11-19): every tool the chat
  called and every tool a `tool_search` made available, in the messages the request still
  carries, seed the next turn (`activationsFromHistory`). The tools array goes out before the
  system prompt, so any change to it re-reads the whole request uncached; the old in-memory,
  12-entry, eldest-evicted cache forgot activations on restart and evicted them on its own.
  Measured in `PrefixCacheSimTest` (each array change costs a session about 2.5 cost points).

## Files

- `data/ai/tools/ToolExposure.kt` — `exposedTools()`, `MAX_ACTIVATED_TOOLS`, core set.
- `data/ai/tools/ToolSearchTool.kt` — the meta-tool.
- `data/ai/GenerationLoop.kt` — builds the per-step list through the exposure gate.
- `data/model/Assistant.kt` — `toolSearchEnabled`.

## Known limits

- v1 scores by keyword match; no embeddings.
- Activation lives in the conversation's own messages (F5): it survives a restart and follows a
  branch or fork; a new chat starts from the core set again.
