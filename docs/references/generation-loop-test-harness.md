# Driving `GenerationLoop.generateText` in a JVM test

**Audit item:** 2026-10-23 6.2. **Status:** implemented 2026-10-30 —
`app/src/test/.../data/ai/GenerationLoopHarness.kt` (fakes + a scripted, non-streaming provider) and
`GenerationLoopTurnTest.kt` (two-step same-tool turn, approve / deny and resume, hardline refusal,
unattended per-call-consent refusal, fail-closed policy for an unclassified tool). Two things the
recipe below did not know: the loop wraps every tool in `withApprovalPolicy()`, so a test tool
needs a real policy-classified name (e.g. `search_web`) to run unasked; and the scripted provider
only answers `generateText` (set `Assistant(streamOutput = false)`). The provider has since learned
`streamText` too (`GenerationLoopHarness(stream = true)`).

## The harness today (2026-12-07)

The sections after this one are the original recipe, kept as history. What a new loop test uses now:

- **`GenerationLoopHarness(context, replies, ...)`**: `stream` (the streaming path, the app default),
  `memoryUsedIds` (memory on, with these ids "carried" each step), `tokenBudgetHardCap` (the
  assistant's hard cap). It exposes `loop`, `settings`, `model`, `assistant` and `provider`.
- **`run(messages, tools, ...)`** returns the conversation as the loop last emitted it. Knobs:
  `isToolAutoApproved`, `autoApprove` / `autoApproveWithTripwire` (the full approval hook),
  `isHeadlessPerCallConsentBlock`, `refusesPersonalRead`, `parksWhenAway`, `hostGrantLive`,
  `pauseHostGrant`, `ephemeral`, `continueReply`, `room`, `onAfterToolExecution` (mid-turn
  compaction), `turnClock`, `probeTarget`, `othersTurn` / `othersRefusal` and
  `tokenBudgetBaseline`.
- **`runToFailure(messages, tools)`** returns the last emitted conversation and the failure, for a
  turn that throws (a script that runs out, a context-limit error).
- **`ScriptedProvider`** records `requests`, `sessionIds` and `toolNames` per request, and
  `failures[n]` throws instead of answering request `n` (1-based) without using up a reply.
- A parameter the harness does not forward (for example `maxSteps`): call
  `harness.loop.generateText(settings = harness.settings, model = harness.model, ...)` directly
  and collect the flow (`GenerationLoopStepOutcomeTest` does this).

Tests built on it: `GenerationLoopTurnTest`, `GenerationLoopStepPathsTest` (token cap, cut-off call,
parallel batch, mid-turn compaction, context-limit retry), `GenerationLoopResumeGateTest` (the
re-checks before an approved call runs, and their order), `GenerationLoopStepOutcomeTest` (a reply
still waiting for approval, the extra look before "done", the wrap-up after the last step),
`LoopGuardRoundWindowTest`, `RecordingTurnClockTest`, `ParkedSiblingRepairTest`,
`ScreenPressCautionLoopTest`, `ShellGrantSuspensionTest`, `YoloTripwireLoopTest`, `CutOffReplyTest`,
`ContinueReplyTest`, `DailyBriefWireTest` and the room scenarios in `room/RoomTurnScenarioTest`.

Where a test lands in the loop: `generateText` builds one `TurnRun` per turn (see
chat-generation-pipeline.md). `stepGuards` holds the per-step stops, `runModelStep` the request and
the approval of each proposed call (`decideProposedCall`), `runToolBatch` the re-checks before a
call runs (`refusalBeforeRun`) and the batch itself, `finishTurn` the stop reason and the wrap-up.

## Why this mattered (2026-10)

`app/.../data/ai/GenerationLoop.kt` is ~1,050 lines and `generateText` alone is ~1,040 of them. No
test anywhere constructs the class, so the loop's actual behaviour — turn iteration, tool
execution, stop reasons, truncation handling, cancellation — is covered only by source-text pins.
Batch 3 rewrote five of those behaviours (absolute deadline, byte caps, truncation as terminal,
stream integrity, parallel slot merging) and every one of them was verified by pinning the source
text plus a pure helper. This harness is what turns those into runtime evidence.

## What already makes it possible

Every non-obvious dependency of the constructor is an interface, and the provider layer has a
registration hook:

| Dependency | Kind | Test substitute |
|---|---|---|
| `Context` | Android | Robolectric `RuntimeEnvironment.getApplication()` |
| `AgentStrings` | interface (`ai/.../agent/ports`) | trivial fake returning "" |
| `AgentMemory` | interface | fake returning empty recall |
| `ConversationHistory` | interface | fake returning the seeded messages |
| `AgentLogSink` | interface | fake collecting entries |
| `TurnTelemetry` | interface | fake recording `no-op` |
| `SystemPromptBuilder` | concrete class | construct with a fake memory/history; check its constructor before assuming |
| `ProviderManager` | concrete, but **`registerProvider(name, provider)`** | register a fake `Provider<OpenAIProviderSetting>` under `"openai"` |

The seam that matters: `generateText` reaches the network only through
`providerManager.getProviderByType(setting)` → `Provider<T>.generateText(...)`. A fake registered
under the same key returns a canned `UIMessage`, so the loop runs with no I/O at all.

## The first test to write

One test, not a suite — the loop's smallest real behaviour:

```kotlin
@Test
fun `a plain text turn finishes and emits the assistant message`() = runBlocking {
    // fake provider returns one ASSISTANT message with a text part and no tool calls
    val chunks = loop.generateText(settings, model, messages, assistant = assistant, tools = emptyList())
        .toList()
    // assert: exactly one message update, the text arrived, no tool was executed
}
```

Then grow it, one case per Batch 3 item (each is a behaviour that today only has a text pin):

1. a tool round — fake provider emits a Tool part, fake executor records the call, second step returns text
2. `forcedStop` — a tool that always fails until the loop guard trips → `stopReason = "tool_errors"`
3. truncation — provider emits a Tool part with `finishReason = "length"` → the tool is NOT executed and `stopReason = "truncated"`
4. cancel — cancel the collecting scope mid-stream → no `forcedStop` stamped as natural
5. deadline — inject a `turnDeadlineMs` already past → zero tool executions

## Order of work (each step compiles and runs)

1. Write the fakes file (`test/.../data/ai/GenerationLoopTestFakes.kt`): provider, strings, memory,
   history, log sink, telemetry.
2. Construct the loop in a Robolectric test and assert it instantiates — no behaviour yet.
3. Add test 1 above.
4. Add tests 2–5 one at a time; each should REPLACE the corresponding source pin from Batch 3 and
   lower the source-pin ledger.

## Known friction

- `Provider<T>` is generic over the setting type; the fake must implement the same interface
  (`generateText`, `listModels`, …) — check the interface before writing it.
- `SystemPromptBuilder` is a concrete class in `app`; if its constructor needs more than fakes,
  that is the one place the harness may need a small seam rather than a fake.
- Robolectric config: `@Config(sdk = [34], application = Application::class)` matches the other
  tests in this repo.
- Build cost: any change under `app/src/test` recompiles the test source set only (~1–2 min), but
  the first harness change may trigger a full `:app` compile (~5–10 min).
