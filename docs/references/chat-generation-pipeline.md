# The chat generation pipeline

From a message he sends to the finished reply: which class does what, and in which order.

| Class | Job |
|---|---|
| `ChatService` | the door: owns the chats' sessions, the queue and the public calls (send, regenerate, Continue, stop) |
| `TurnRunner` and its steps (`service/chat/turn/`) | one chat turn: what goes to the model, the reply on its way into the chat, what happens after it |
| `GenerationLoop` (`data/ai/`) | the model and its tools, step after step, as a flow of chunks |
| `ConversationSession` | one open chat: its live state, the running job, the status line, the queue |
| `InputMessageTransformer`, `OutputMessageTransformer` | change the messages on their way to the model, and the reply on its way back |

## Before the turn

`ChatService.sendMessage` queues the message; `sendQueuedMessage` runs it in the chat's own job. It
loads the chat, closes calls an earlier run left open (`prepareHeadlessConversation`), runs the
assistant's user-side regexes over the text (`preprocessUserInputParts`), saves the message, and asks
whether the fast-path router or a room's round takes it. If neither does, it calls
`handleMessageComplete`, which only passes on to `TurnRunner.run`. Regenerate, Continue, long tasks,
a room member's turn (`RoomHost`) and an approval's resume (`TurnRunner.reenterReply`) come in the
same way. What differs between them is the `TurnAttempt` they pass.

## One turn, step by step

`TurnRunner.run` is the order of the steps. Each step reaches the engine only through `TurnHost`
(built in `ChatEngineHosts.kt`), never the whole `ChatService`.

1. **Resolve** (`TurnResolver` → `TurnContext`). Settings, deadline and clock, the chat as it stands,
   who answers, whether someone else started the turn, the room, the failover chain and the model.
   These facts hold for the whole attempt. The step runs outside the stream's error handling: with no
   model, or with the provider switched off, it throws to the caller, which pauses the queue. A retry
   brings the first attempt's deadline, clock and chain with it. `TurnRoom` is null outside a room.
2. **Read the chat** (`TurnHistoryLoader` → `TurnHistory`). Repairs open calls, checks the MCP server
   names (a bad one is reported, the step returns null and the turn is over), takes the compacted view
   or makes one, and shapes a room member's list. The list holds the stored messages as they are: how
   a room member sees its colleagues is applied later, in the request itself.
3. **Add the rest of the request** (`TurnInputsBuilder` → `TurnInputs`). Memory recall and tool
   building run at the same time, each on IO; then the room's prompt part, a short output limit for a
   room's side talk, and what the chat has already spent (for the assistant's hard cap).
4. **Stream** (`TurnStream`). The call into `GenerationLoop.generateText` with everything the loop asks
   back while it runs: approvals, refusals, his mid-task notes, a compaction after a tool step, the
   reflection on a forced stop. Nearly every parameter of `generateText` has a default that means "no
   such rule": an argument left out here still compiles and switches that rule off.
5. **Write back** (`TurnWriteBack`, one per attempt). Holds the newest chunk and puts it into the chat
   at most every 50 ms, at once when a tool starts. It alone owns the lock and the delayed flush. It
   writes by message id, so an edit made meanwhile stays, and tags a room member's messages.
6. **End** (`TurnEnd`), however the stream ended. Frees the phone, applies the last chunk, marks a
   stopped reply, saves (also when the job was cancelled), ends a task's shell grants, posts the
   approval or "done" notice, sets the unread dot.
7. **Choose** (`decideNext` in `TurnDecision.kt`), see below. `TurnRetries` holds what the retries do.
8. **Finish** (`TurnFinish`). A failure: mark, pause the queue, save, continue a dropped reply once, else
   the error card. A success: his late notes, save, then in the background the title, memories and
   commitments, the task check, the continuity record, and the budget alert.

Two small objects are shared between steps and read at the moment of use, never copied: `TurnView` (the
compacted view and the steps a compaction folded out of the reply, both replaced in the middle of a
turn) and `TurnProgress` (what the stream leaves behind for the steps after it).

## What happens after the stream

`decideNext` takes `TurnFacts` and returns a `TurnNext`. It reads no store, clock or chat, so every rule
is a row in `TurnDecisionTest`.

| `TurnNext` | When |
|---|---|
| `ShrinkAndRetry` | the request was too long and the chat may be summarised; once per turn |
| `SwitchModel` | another model can help, the chain has one, and the failed step wrote no words |
| `Reflect` | the app stopped the turn (steps, loop guard, tool errors) and he is there to see it; once per turn |
| `RetryWithGuidance` | that look found a way |
| `Settle` | none of these: the status line clears, then the chat is read for a reply to pick up |
| `ResumeReply` | the connection dropped after the reply had text; at most twice |
| `Fail`, `Finish` | the end |

**A new kind of retry is a new `TurnNext`**: a line in `decideNext`, a row in `TurnDecisionTest`, a function in
`TurnRetries`. The runner asks again after a step that came to nothing (no summary was made) or that
brought news (the reflection). A fact that has to be read late is read in the step before the question,
as `Settle` does, never up front. A Stop only clears the status line and goes on to the caller.

A retry writes into the reply again through `TurnRunner.reenterReply`, which calls `run` from inside the
turn. It is a call and not a loop on purpose: the cost set aside from the reply is put back when that
call returns, also when it was stopped. See `generation-loop-internals.md`, "Writing into a reply again".

`TurnLineBudgetTest` keeps all this split: at most 400 lines for a file and 150 for a function in
`service/chat/turn/`, and a limit each for `ChatService.kt` and `GenerationLoop.kt` that only goes down.

## Inside `GenerationLoop`: one run (`TurnRun`)

`generateText()` builds one private `TurnRun` and calls `runTurn()`. What the run carries from step to step
is kept in its properties, and every emit goes through the flow's own collector.

| Method | Job |
|---|---|
| `runTurn()` | the planning pass, then the run's clock, the steps, `finishTurn()` |
| `stepGuards(stepIndex)` | before each step: time limit (`turn_budget`), hard token cap (`token_budget`), the sub-agent's limit, the loop guard; true ends the steps |
| `buildStepTools()` | the full list (`toolsFull`) and what the request shows (`toolsInternal`, tool search); a held-back tool can still be called by name |
| `runModelStep(stepIndex)` | one request and the calls it proposes, each judged by `decideProposedCall` (safety floor, presence, card or grant) |
| `runToolBatch(...)` | runs, refuses or answers the calls (`refusalBeforeRun` checks again first), writes the results into the reply, may compact |
| `finishTurn()` | which memories were used, the stop reason, the closing words, the last marks on the reply |

`runModelStep` and `runToolBatch` return a `StepOutcome`: `Proceed(calls)`, `Continue` (next step) or `Stop`. A reply
that still waits for approval and has nothing to resume ends the steps; one with approved, denied or
answered calls goes straight to `runToolBatch` without a request. A cancellation is never swallowed.

## Input transformers

Run in this order when a request is built; each gets the one before's result.

| Transformer | What it does |
|---|---|
| `TimeReminderTransformer` | puts the time before a user message, as a synthetic one (first message, or a long gap) |
| `PromptInjectionTransformer` | mode injections and lorebook entries |
| `PlaceholderTransformer` | `{{placeholder}}` values |
| `DocumentAsPromptTransformer` | attached documents as text |
| `OcrTransformer` | text read from pictures |
| `ResearchDepthTransformer` | the research depth he picked for the message |
| `TemplateTransformer` | the message template (Pebble) |
| `WorkspaceReminderTransformer` | the workspace's paths, when the assistant has one |

In a turn someone else started, OCR and placeholders are swapped for versions that use nothing of his, and
the workspace reminder is left out. `PromptInjectionTransformer` can insert before or after the system
prompt, at the top or bottom of the chat, or at a depth counted from the newest message.

## Output transformers

| Transformer | While streaming (what is shown) | When the reply is finished |
|---|---|---|
| `ThinkTagTransformer` | `<think>` becomes a reasoning part | the same, for good |
| `Base64ImageToLocalFileTransformer` | | pictures move from base64 into files |
| `RegexOutputTransformer` | the assistant's output regexes | |

## Tools

`ChatToolAssembly.buildConversationTools()` builds the list for a turn and for a rerun, in this order: web search and
research, the assistant's built-in tools, the room's tools, workspace tools, skills, past chats, MCP tools
(`mcp__<server id>_<server>__<tool>`). A sub-agent's scope, an unattended run and a turn someone else started each cut
it down. The memory tools come from the loop's own port (`AgentMemory`).

A call's `approvalState` is `Auto`, or `Pending` until he answers: `Approved` runs it, `Denied` tells the model why
not, `Answered` hands his words over as the result. `ChatService.handleToolApproval()` writes the answer and
re-enters the reply.

A tool result over 32 KB is cut. With a workspace shell the first 4 KB stay in the message and the whole text goes
to `/tool_outputs/`, with a line that says how to read it; without one the middle is cut out.

## Planning and reflection

- **Planning** (`PlanningPass`). A task-shaped message (12 words, or 24 CJK characters) to a model that does not
  reason by itself, in an attended chat: a fast model drafts a few steps. They ride at the end of the request, never
  in storage, and show folded in the finished reply. Any failure means no plan.
- **Reflection** (`ReflectionPolicy`). A turn stopped by its step limit, the loop guard or tool errors: a fast model
  gives up, and the reason shows under the reply, or gives guidance, and the turn runs once more with at most 12 steps.
  Never for a time limit, an unattended run or a room member.

## Sessions and notices

A `ConversationSession` counts its users (`acquire()`, `release()`); with none left and no reply running it closes after
5 seconds. While the app is in the background a running reply shows as an ongoing notice
(`CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID`, at most every 750 ms); its end posts "done" or the approval question
(`CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID`).

## Files

```
app/src/main/java/me/rerere/rikkahub/
├── service/
│   ├── ChatService.kt              the door, sessions, queue
│   ├── ChatEngineHosts.kt          what each part sees of the engine
│   ├── ChatSupportFunctions.kt     TurnAttempt, Continue, the failover chain
│   └── chat/
│       ├── turn/                   one chat turn (above)
│       └── Chat*Controller.kt      approvals, compaction, saves, background jobs, notices
└── data/ai/
    ├── GenerationLoop.kt
    ├── transformers/
    └── tools/
```
