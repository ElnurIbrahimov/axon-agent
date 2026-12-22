# Chat-engine test rig

`ChatEngineRig` (`app/src/test/java/me/rerere/rikkahub/testsupport/chat/`) builds the real
`ChatService` in a Robolectric test. It replaces only four things and keeps all other production code:

| Swapped | With | Why |
|---|---|---|
| The model | `GatedScriptedProvider`, registered as `openai` | scripted replies, one script per model id; a reply can pause mid-stream |
| Built-in tools | a `LocalToolSource` returning the test's tools | a scenario picks its tools |
| Settings | `SettingsStore` over an in-memory DataStore | no files, no keystore |
| Foreground service | a no-op `ChatForegroundGate` | Robolectric never confirms `startForeground`, so every model round would wait out the 5 s startup timeout |

The app's own Koin modules (`appModule`, `dataSourceModule`, `repositoryModule`) supply the
rest, overridden only for those four plus an in-memory `AppDatabase` and the loop's dispatcher
(below). The real `message_fts` is an FTS5 table whose `simple` tokenizer is native code the JVM
can't load, so the rig creates a plain table with the same columns in its place.

## Threads and time (2026-12-12)
Scenarios built on the first version of the rig flaked on CI and under load, and three of them were
deleted instead of fixed (`c0e929505`, `f57f8f1c3`, `1ad3314b9`). The rig now keeps as much as the
code allows on the test thread, in one order:
- **Main.** Robolectric's main looper is the test thread; the rig idles it while it waits.
- **The database.** Room's query and transaction executor posts to the main looper, so every read
  and write runs on the test thread in the order it was asked for (it used to be a pool of four
  threads). Room runs a transaction inside `runBlocking` on that executor, so a transaction body
  must not wait for Main; the app's bodies are DAO calls only.
- **The turn.** `GenerationLoop`'s `dispatcher` seam is `Dispatchers.Main` in the rig (production:
  `Dispatchers.IO`), so a reply is produced and collected on the test thread with no `flowOn`
  buffer between them: its chunks, pauses and failures reach the engine in one order.
  `ChatEngineRig(tools, loopDispatcher = Dispatchers.IO)` puts the turn back on its own thread,
  for a scenario about that buffer (`TurnDispatcherBoundaryTest`).
- **Time.** The looper's clock follows the wall clock (it used to jump 10 ms per 5 ms sleep, about
  twice real time), so delayed Main work (the stream coalescer's trailing flush, a timeout) runs
  when it would on the phone, in step with the delays on real threads.
- **Waiting.** No sleep: with nothing due, the test thread waits on the looper's queue and wakes at
  the next post or the next scheduled task, capped at 5 ms.

What still runs on real threads, and why: `ChatService`, its controllers, `GenerationLoop` and
`ConversationRepository` name `Dispatchers.Default` and `Dispatchers.IO` directly at over 30 call
sites (the session scope, tool bodies, parallel tools, the streaming-persistence writer, memory and
side jobs), and DataStore keeps its own threads. There is no seam for them short of a production
change across those files; their work interleaves with the test thread as it does on the phone,
which is why the wait is capped (they can change what a wait reads without posting to Main).

## Seams in production code
None of these change behaviour; production uses the defaults.
- `ChatService(..., foregroundGate: ChatForegroundGate = ChatGenerationForegroundService)`, with
  `ChatForegroundGate` implemented by the service's companion.
- `ChatService.localTools: LocalToolSource`, which `LocalTools` implements. Koin binds
  `LocalTools` to it.
- `AppScope(dispatcher = Dispatchers.Main, onUncaught = log)`. The rig records uncaught failures
  in `rig.uncaught`.
- `GenerationLoop(..., dispatcher = Dispatchers.IO)`. The rig passes `Dispatchers.Main`.

## Writing a test
```kotlin
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MyScenarioTest {
    private lateinit var rig: ChatEngineRig
    @Before fun setUp() { rig = ChatEngineRig(tools = listOf(myTool)) }
    @After fun tearDown() = rig.close()

    @Test fun scenario() {
        rig.provider.script(MODEL_ID, reply("Hello world", pauseAfterChunk = 1), reply("next"))
        val id = rig.newChat(history)
        rig.send(id, "hi")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))      // the reply stands at "Hello"
        rig.drive { rig.service.stopGeneration(id) }        // act while it is half written
        rig.awaitIdle(id)
        val saved = rig.persisted(id)!!                    // what the database holds
    }
}
```
- Create the rig in `@Before`, not in a field initializer: the Robolectric application must exist
  first.
- The test runs on the main looper, and ChatService posts to `Dispatchers.Main`. Never call a
  ChatService suspend function with `runBlocking`, because the looper would stall. Use
  `rig.drive { ... }`, which runs the block on the app scope and idles the looper until it ends.
- `awaitState`, `awaitIdle` and `awaitGate` idle the looper with its clock following the wall
  clock, so delayed work on Main, such as the stream coalescer's trailing flush, runs as it would
  in real time.
- Never block the test thread on database work (`runBlocking { dao.x() }`): the database runs on
  that thread. Use `rig.drive { ... }`.
- The tool-approval preferences (the YOLO switch) and the approval stats are one DataStore each for
  the whole test run, not per rig. A test that turns YOLO on turns it off again in its teardown,
  or every later class's approval scenarios run their tools unasked and wait for a card that
  never comes. DataStore runs an update on its caller's dispatcher while it holds its lock, and
  Main's queue is cleared between tests: an update left waiting for Main holds that store for
  every later test (the approval stats are written off Main for this reason).
- A tool that is not in the policy tables asks for approval. Approve it with
  `rig.service.handleToolApproval(id, toolCallId, approved = true)`.
- `GatedScriptedProvider.requests` records every request (model id, messages, streamed or not,
  the reasoning level, and the tools it carried by name in `toolNames`).
- Each recorded request also has its longest answer (`maxTokens`), its cache key (`sessionId`) and,
  when the scenario sets `rig.provider.statusNow`, the chat's status line as it went out.
- With a fast model set, the title, the extraction and the check after a turn run at the same time,
  in no fixed order. `rig.provider.sideAnswer = GatedScriptedProvider.Companion::afterTheTurn`
  answers them from their prompts and keeps them in `sideRequests`, so the scripted replies and
  `requests` hold only the turn itself.
- `rig.provider.loopWasTold` is given every argument the generation loop got for a turn, by name
  (`LoopArguments`), each time a turn streams a request. `TurnArgumentsScenarioTest` compares them
  with what the loop uses when it is told nothing, so an argument a change forgets is named there.
- `rig.provider.diskNow` is read as each request of a turn goes out (`Recorded.onDisk`), and
  `failedReplies` counts the scripted failures so far.
- `AppForeground` puts the app in the background (or in front) for a test about notices, and puts it
  back: the state is one object for the whole test process.
- `rig.provider.maxRequestChars` is the model's window in characters: a longer streamed request is
  refused as too long and counted in `refusedTooLong` (`MidTurnCompactionScenarioTest`).
- `rig.toolSourceOverride = rig.koin.get<LocalTools>()` gives the engine the app's real built-in
  tools, picked by the assistant's own switches, instead of the rig's fixed list.
- A restart: `rig.endProcess()` stops that rig's coroutines (as when the phone kills the app) and
  returns its database, still open; `ChatEngineRig(tools, database = it)` is the app started again
  over what was saved (`ApprovalRestartScenarioTest`). Close both rigs; a second close does nothing.

## Rooms: the router's answers
A room asks its router (`RoomRouter`) whom an unaddressed message is for, as one background call
whose prompt starts with `RoomRouter.PROMPT_HEAD`. The rig answers those calls itself, so a
scenario scripts its members exactly as before and their reply numbers do not move:
- `rig.provider.route(answer, ...)` queues the router's next answers, one per call, as raw text
  (`"""{"to": ["Leonie"], "everyone": false, "greeting": false}"""`, or something unreadable to
  test the fallback).
- With nothing queued, a call reads `GatedScriptedProvider.NOBODY_IN_PARTICULAR` (the message is for
  the group in general: the host answers first, then the others take their turns).
- `rig.provider.routerPrompts` keeps every router prompt, in order, apart from `requests`; a
  scenario that needs no call (an @name, a swipe-reply, a whisper) asserts it stays empty.
- `rig.provider.routeUsage` sets the usage each router answer reports, for a scenario that checks
  the call lands in the room's spend.

## What it covers today
- `ChatEngineRigSmokeTest`: send and save, a paused stream, a stop mid-stream, and approval
  (park, approve, run once).
- `ChatEditDuringReplyScenarioTest` (S1, R1.2): an edit or delete during a reply stops it first.
- `ChatCompactionFailureScenarioTest` (S6, R2.5): a failed mid-turn summary doesn't end the turn.
- `ChatTurnTicketScenarioTest` and `TelegramTurnBridgeScenarioTest` (S5, R3.6): a message sent
  while another turn runs gets its own reply, in the engine and as Telegram posts it.
- Rooms: `RoomRouterScenarioTest` (the router's call, its spend and its fallback),
  `RoomInTurnScenarioTest` (who answers in what order, room_pass, the host answering alone over the
  cap), `RoomPassScenarioTest`, `RoomHearOutScenarioTest`, `RoomMindChangeScenarioTest` and the other
  `Room*ScenarioTest` classes in `service/`.
- `LocalRequestReportTest` (`data/ai/local/`): what the llama.cpp and LiteRT providers receive for
  a realistic assistant over three turns, and what their own trimming keeps; it writes
  `app/build/reports/local-request-report/report.md`.
- The turn itself, corner by corner: `TurnModelScenarioTest` (which model, and what stops a turn
  before it asks), `TurnCompactionScenarioTest`, `TurnTokenCapScenarioTest`,
  `TurnNoticeScenarioTest`, `TurnEndingScenarioTest`; what a turn starts with, how long a shell grant
  lasts and the calls around a turn: `TurnInputScenarioTest`, `TurnGrantScenarioTest`,
  `TurnAfterScenarioTest`; what it leaves out when he is not in it, a member's own turn in a room, and
  every argument of the generation loop: `TurnPresenceScenarioTest`, `TurnRoomScenarioTest`,
  `TurnArgumentsScenarioTest`.

## Turn transcripts
`TurnTranscriptTest` plays twelve scripted chats and compares everything each one did with a JSON
file in `app/src/test/resources/turn-transcripts/`: every request and what was on disk as it went out,
the work after the turn, the saved chat, the cards, the notices, the status line, the queue.
`TurnTranscript` (testsupport/chat) writes the text; the class comments say what is left out and why.
It is the check for a change that is meant to change nothing.

Recording is on purpose only, from code known to be right, and the diff of the files is read before
it is committed:

```bash
TURN_TRANSCRIPTS_RECORD=1 ./gradlew :app:testFullDebugUnitTest --tests "*.TurnTranscriptTest" --rerun
```

A missing file fails and a different one fails at the first difference; what this run did is then in
`app/build/reports/turn-transcripts/`. `TURN_TRANSCRIPTS_PLAYS=20` (without the first variable) plays
each chat twenty times in one run and wants the same text every time. `TURN_TRANSCRIPTS_LOOP=io` runs
the loop on a thread of its own, as on the phone; it never records.

## Telegram turns
`TelegramTurnBridge` (service/) is the part of a Telegram turn after its message is queued:
streaming into the placeholder, approval and ask_user keyboards, the final answer. It reaches
Telegram only through `TelegramTurnOutput`, so a test drives it over the rig's real engine with
`FakeTelegramTurnOutput` (testsupport/chat), which records one line per call:

```kotlin
val out = FakeTelegramTurnOutput()
val bridge = TelegramTurnBridge(rig.service, rig.settings, rig.scope, out)
val ticket = rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("hi")))
rig.drive {
    bridge.awaitTurn(id, ticket, placeholderId = 7L) { baseline }
    bridge.finish(id, 7L, { baseline }, generationError = null)
}
// out.finals() == ["edit-html 7: <the reply>"]
```

`TelegramBotService` keeps what is not the turn itself: the whitelist, commands, the conversation
lookup, downloads, the ledger row, the headless marks and the session reference.

Found with the rig on its first run: `GenerationLoop` cannot finalize a stopped reply itself, since
a cancelled flow refuses any further emission. Every stopped reply was saved without its
`cancelled` stop mark. `ChatService` stamps it (`withStopMark`, `withRoomStopMark` in rooms), and
the loop no longer tries.
