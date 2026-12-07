# `:agent` extraction - dependency analysis and staged plan

**Audit reference:** 2026-10-18 P2.1.1. **Status:** PARKED since 2026-12-07 (see "Parked"
below). The ports and the dependency gate that landed stay; the module move itself is not
being done. This document stays the source of truth for the slicing order and the acceptance
criteria, should the move ever be picked up again.

## Parked (2026-12-07)

The separate `:agent` module is parked until build time is the real pain. Measured on
2026-12-07:

- `GenerationLoop.kt` is about 4,480 lines. `generateText` keeps its public signature and only
  builds one private per-turn class (`TurnRun`: `runTurn`, `stepGuards`, `buildStepTools`,
  `runModelStep`, `runToolBatch`, `finishTurn`); the file was restructured in place, not split.
- The loop names about 75 `:app` symbols from 19 other `:app` packages (tools and their policy,
  rooms, sub-agents, cost guards, browser, service, datastore, files, ...), plus helpers from its
  own package. Each would need a new port or would have to move with it.
- `ChatService` and the loop's tests stay in `:app` either way (about 23 test files read
  `GenerationLoop.kt` as text), so build and test time would barely change.
- A safety check (the hardline floor, YOLO's tripwire, the others' safe list) behind an
  injectable interface can be bound to a no-op by mistake; today they are direct calls.

What stays: the six ports in `:ai` (`AgentStrings`, `ConversationHistory`, `TurnTelemetry`,
`ToolTracer`, `AgentLogSink`, `AgentMemory`), the `StreamRetryBudget` policy, and
`ModuleBoundaryTest` with every check below. Nothing was deleted.

## What "agent" means here

The agent layer is today *inside* `:app`:

- `data/ai/GenerationLoop.kt` (~4.5k lines): the turn loop, streaming, retries, tool
  dispatch, budget enforcement.
- `data/agentrun/` (`AgentRun`, `AgentRunDao`, `AgentRunRepository`,
  `AgentRunBootRecovery`): the run ledger, Room-backed.
- `data/ai/tools/**` + `ToolPolicyMetadata` + `ToolSurfaceBudget`: the tool registry,
  policy classes, approval/unattended gates.
- Memory/research/sub-agent orchestration that consumes all of the above.

## Measured dependency direction (round 43)

| Module | imports `me.rerere.rikkahub.*` | depends on `:app` |
|---|---|---|
| `:ai` | 0 | no |
| `:common`, `:search`, `:web`, `:local-llm`, `:oauth`, other libs | 0 | no |
| `:app` | - | - |

So there is **no cycle today**: the direction is `app -> ai/common/search/...`. The problem
is that the agent layer lives in the top module and therefore cannot be reused, tested
without Robolectric/Android, or extracted by moving files.

## Why it cannot be a `git mv`

`GenerationLoop` and the run ledger import app-layer symbols directly. A first-generation
`:agent` module would need `:app` (cycle) unless those become ports:

| Blocker (imported from :app) | Port to introduce |
|---|---|
| `BuildConfig`, `R` | `AgentBuildConfig`, `AgentStrings` (injected, defaults for tests) |
| `data.datastore.Settings`, `findModelById/findProvider` | `SettingsSnapshot` interface (already mostly :ai types) |
| `data.repository.ConversationRepository` | `ConversationStore` (read/write messages) |
| `data.repository.MemoryRepository` | `MemoryStore` |
| `data.ai.AILoggingManager` / telemetry | `TurnTelemetry` |
| `service.AgentOverlay`, `RikkaAccessibilityService` | `AgentSurface` (UI-visible actions) |
| `data.files.FileFolders`, `utils.toLocalString` | small pure helpers / `FileLocations` |
| Room DAOs (`AgentRunDao`) | `AgentRunLedger` interface; Room impl stays in `:app` |

The tool *implementations* stay in `:app` (Android APIs); only the registry/policy/budget
types move.

## Progress

- **Stage 0.5 (done):** the first agent policy physically moved to `:ai`:
  `me.rerere.ai.agent.StreamRetryBudget` (backoff, capped Retry-After hint, bounded jitter,
  total wait budget). `GenerationLoop` imports it instead of duplicating the math; the app
  keeps only the loop-specific inactivity watchdog. Pinned by `StreamRetryBudgetTest` (:ai
  behavior) and `ModuleBoundaryTest` (location + no duplication + `:ai` still has no `:app`
  dependency).
- **Stage 1a (done):** first port wired - `me.rerere.ai.agent.ports.AgentStrings`
  (retry status + planning status). `:app` binds `AppAgentStrings` (resource-backed) in
  `DataSourceModule`; `GenerationLoop` no longer imports `R` and no longer reads
  `BuildConfig.DEBUG` (it uses the injected `LoggingConfig` snapshot). Pinned by
  `ModuleBoundaryTest`.
- **Stage 1b (stopped where it was; parked 2026-12-07):** the loop now reaches these dependencies only through ports:
  `ConversationHistory` (recent-chats prompt, `Uuid`-keyed), `TurnTelemetry` (one row per
  attempt), `ToolTracer` (tool/turn JSONL rows; DTOs moved to `:ai`), `AgentLogSink`
  (redacted generation log; `AILogging` moved to `me.rerere.ai.logging`) and `AgentMemory`
  (memory tools, selection/profile prompt, usage stamping; the loop passes
  `MemorySnapshot`s and receives the post-cap ids). `GenerationLoop` no longer names
  `ProviderTelemetryStore`, `classifyStreamError`, `ConversationRepository`,
  `ToolExecutionTraceStore`, `AILoggingManager` or `MemoryRepository`; the eight
  memory-wiring pins now assert the adapter (`AppAgentMemory`) rather than the loop.
  Remaining before the module move: settings snapshot (the loop still takes `Settings` for
  providers/planning/retry/network), `AgentSurface`/`Context` (screenshot/launch/output dir
  are passed through many app helpers), `StyleTracker`/`ConversationSystemAddendum`
  app-side helpers, then the constructor sweep and the new `:agent` module. App bindings
  stay in `:app`.

## Staged plan (each a reviewable PR, each keeps the suite green)

1. **Ports + ledger** (no behavior change): define the port interfaces in `:ai`
   (`me.rerere.ai.agent.ports`), make `GenerationLoop` take them, keep the app bindings.
   Acceptance: `GenerationLoop` no longer references `BuildConfig`/`R`/repositories
   directly; app suite green.
2. **New `:agent` module (empty of Android)**: move `GenerationLoop`, budget/policy
   metadata and the ledger *types* (not Room impls) into `:agent` (depends on `:ai`,
   `:common`). Acceptance: `:app` depends on `:agent`; `:agent` never imports
   `me.rerere.rikkahub.*` (enforced by `ModuleBoundaryTest`).
3. **Tools + orchestration**: move the tool registry glue (already policy-classified) and
   sub-agent/research orchestration behind the same ports.
4. **Cleanup**: delete the app-side copies, keep Room/Android implementations in `:app`.

## Acceptance gates (already enforced)

`ModuleBoundaryTest` (app unit tests) fails when:

- any non-`app` module imports `me.rerere.rikkahub.*` (catches a leaked layer/cycle),
- any non-`app` module declares `project(":app")` in its build file,
- this document disappears or loses the staged plan.

The test is the line in the sand: stages above may take several rounds, but none of them
may introduce a back-edge.

## Non-goals

- No big-bang move of `GenerationLoop` + tools in one change (unreviewable, and the
  audit explicitly asked for reviewable PRs).
- No behavior change in the agent loop as part of the extraction; it is a structure-only
  refactor, verified by the existing suite plus the boundary gate.
