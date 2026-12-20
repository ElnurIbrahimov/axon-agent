# Crew — a lead, its crew members and crew chats

Rooms and Teams are one system since B7 (2026-12): the **crew**. A crew is a lead assistant plus
its seats. Each seat runs as a **crew member**, a full assistant kept in the hidden "Crew members"
group. Crew members work two ways:

- **as helpers**, in the background: the lead hands them work with `subagent_dispatch` (or he names
  one with `@Name`), they run side by side in their own child chats, and one joined answer comes
  back;
- **in a crew chat** (what used to be a room), where several assistants share one conversation and
  answer in turns, like a group chat.

A **crew task** ("Crew task: …") uses both: read items run as helpers, act items as visible turns
with approvals, in a crew chat or in a 1:1 chat with the lead.

Code names stay as they were (`room/`, `RoomConfig`, `subagent/`, `SubAgentProfile`, the
`room_*` tools); only the words he reads changed. Design: `b7-crew-design.md` of the 2026-12-12
fix program. Tool parameters are also listed under "Parameter changes (Crew, B7)" in
[tool-surface.md](tool-surface.md).

## The crew model

### Lead, seat, crew member

| Lives on the seat (`SubAgentProfile`, per lead) | Lives on the crew member (`Assistant`) |
|---|---|
| seat id (`agent_runs.agent_id`, `SubAgentRun.agentId`) | id (derived, below), name, avatar, look, accent |
| `enabled`, `description` (the line the lead routes on), `tools`, `readsWeb`, `memory` | `systemPrompt` (its persona), `chatModelId`, `roomRole`, `roomVoice` |
| `maxTrips`, `timeoutSeconds`, `maxTokensPerRun` | runtime settings copied from the lead when it was made |
| `autoDelegate` ("only when I @mention it"), `lessons` | `enableMemory` (on for "its own memory") |
| copies of name, look, accent, image and avatar, so old cards still draw | the "Crew members" tag |

- **A seat** is `lead.subAgents[i]` with `linkedAssistantId` set to its crew member. The roster is
  `Assistant.subAgents`, inside the assistants JSON in DataStore (no Room table), read entry by
  entry (`LenientSubAgentListSerializer`): a broken entry is skipped and logged, the assistant and
  the other seats stay.
- **A crew member** carries the reserved tag `CREW_MEMBERS_TAG_ID` (`data/model/Crew.kt`). It is
  left out of every picker that starts, shares to or moves a chat (`pickableAssistants`), of the
  new-crew-chat sheet and a crew chat's Add list, of the backup browser's import list, and of
  Doctor's assistant count and tool groups. Settings › Crew members opens the assistants page on
  that tag, under that name, with no "+" (a member is made from its lead's crew) and no Copy of a
  member; the assistants page shows them only under the tag. The tag can be neither renamed nor
  dropped while a member carries it, nobody else can be given it, and deleting the last assistant
  one can chat with is refused. Deleting a member also takes the seats linking to it, and Undo
  brings both back.
- **Saving a seat** (the add or edit sheet in the side panel, `SubAgentRosterOps.saveCrewSeat`) is
  one settings write. A new seat gets its crew member (a copy of the lead, as below, on the lead's
  model unless he picked one) and is linked to it. The sheet opens on the member as it is (name,
  look, colour, instructions, model, its own memory) and writes back only what he changed there,
  so an edit made on the Crew members page is never overwritten; the seat's own model override is
  cleared. A member with no model runs on the app's default chat model, and the sheet says so.
- **One name and face.** The member's name, look and colour reach every seat running as it, from
  the seat sheet and from the Crew members page alike (`mirrorOntoSeats`). A name another seat on
  that crew already has stays as it was there, so no crew gets two seats with one name. A seat
  linked to one of his own visible assistants (from before B7) runs as that assistant, which no
  crew edit changes.
- **Resolution.** A dispatch resolves the calling assistant's own seats only (`SubAgentRoster`),
  snapshotted at dispatch; editing a seat mid-run changes nothing for that run. The persona is the
  crew member's instructions plus the seat's lessons; the model is the request's `model_id`, else
  the seat's override, else the member's own.
- **Memory.** `none` (default), `shared` (runs in the lead's memory scope, with the member's
  instructions and model) or `own` (the member's own memories). A String, not an enum, so an
  unknown value never breaks the decode.

### The migration (`CrewIdentityMigration`)

Pure and idempotent, run on every settings decode and on every restore:

1. Each unlinked seat on an assistant's roster gets a crew member cloned from its lead (the child
   used to run **as** the lead, so its tools, prompts it injects and request parameters stay the
   same), with the seat's persona (without its lessons), model (else the lead's), face and routing
   line; no memory, no crew of its own, not the lead's tags, no shared files, and none of the lead's
   request headers (see "Request headers" below).
2. The shared library (`Settings.subAgents`) became seats on every assistant with crew helpers on,
   unless that roster had the entry by id or by name. An entry that landed on no roster became a
   member of its own (on no crew), so its persona is kept. The library is then empty; the field
   stays so old JSON decodes.
3. The tag is added once some assistant carries it.

Member ids are derived, never random (`CrewIds.member(leadId, seatId)`): decode runs on every cold
start until the first write, and an old backup restored over a migrated phone must find the same
members, their chats and memories. A member that exists is never overwritten (he may have edited
it). Importing an assistant from a backup brings its linked crew members along. Crew members do
not follow later edits to their lead, with one exception (`withCrewFollowingLead`, 2026-12-16): a
member whose seat has no model of its own, still on the lead's model, follows a model switched on
the lead (its Basic page, the app's model picker, Telegram's /model). A model he set on the member
or its seat stays.

### Request headers (`requestHeadersOf`, 2026-12-16)

A lead's request headers (a proxy key, a token) are never copied into its members: a member stores
only its own. Who gets which header is decided where each request is built (`GenerationLoop`):

- A crew member gets its own headers, plus its leads' **current** headers, each lead's only when the
  request goes to that lead's provider (the lead's chat model, else the app's default model as it is
  at that moment). A key rotated on the lead, or filled in again after a restore without
  credentials, reaches the member's next request. A member header of the same name wins.
- A crew, sub-agent or room run sends the assistant's own headers only when the request goes to the
  provider of that assistant's own chat model. That covers a seat sharing its lead's memory (it runs
  as the lead on the seat's model), a sub-agent's `model_id`, and a room's per-member or mixed
  models.
- An ordinary one-to-one chat (a per-chat model he picked, smart routing, failover) sends the
  assistant's own headers as always.

The cost: a member on another provider than its lead's gets none of the lead's headers; he adds the
header that provider needs on the member itself.

## Where he sees it

- **The side panel's Crew section** (`DrawerCrewSection`): the current assistant's crew in his own
  order (face, name in its colour, the line the lead routes on; while one works, in any chat, its
  ring orbits and a pulsing dot says what it is doing; one he turned off reads "Off"), then the
  crew chats across assistants with "Show all crew chats" and "New crew chat". With no crew and no
  crew chat it is one "Add a crew member" row. Shown only while the search is empty.
- **The add and edit sheet**: start blank or from a template (Researcher, Writer, Critic, Coder,
  Sceptic), then form, glaze, finish or his own image, the routing line, instructions, model,
  abilities (only tools that run on their own), memory, limits, and whether the lead may call it
  unasked. The desk sheet shows its runs, Teach, Ask directly, Turn off and Remove (with Undo).
- **"Bring the crew in"** (top bar of a 1:1 chat whose lead has a crew member who can work, and the
  crew chat sheet): the chat becomes a crew chat led by its assistant, with the working seats'
  crew members in roster order, up to 6 with the lead (members that were deleted do not count;
  `CrewChat.bringIn`). A chat that was not one answers on mention, talk-only unless he picked work
  mode or a crew task is running there. In a 1:1 with no crew, the chat options' crew chat row
  reads "Add a crew member" and opens the add sheet.
- **The `@` palette** (`roomMentionProvider`): in a crew chat its members and `@everyone`; in a 1:1
  chat the lead's crew with each one's routing line, no `@everyone`, listed above recent chats on a
  bare `@`, a name that starts with the fragment before one that only contains it. The insert ends
  with a space: a mention glued to the next word (`@Writercheck`) does not parse.
- **The crew-task card and the "Crew task" chip** show in a crew chat and in a 1:1 chat with a
  lead (the chip not in a sub-agent's log or an aside), so a paused 1:1 task's question ("used its
  turns", "waiting for your OK") shows with "Carry on". A 1:1 task whose crew is gone ends with a
  notice on his next message, so its card says the crew is gone and offers End only. While a
  helper works an item in the background, the item's line says what it is doing.
- **Doctor's "Crews" row** (`crewRosterStatus`): a seat whose model, or whose member's model, no
  longer exists; a seat that runs as a deleted assistant; two crew members with one name on a crew
  (dispatch refuses the name); crew members no seat links to any more (with a way to the Crew
  members page).

## Helpers

**One tool.** `subagent_dispatch` takes `tasks: [{agent, task, label}]` (at most 6) and
`wait: "all" | "any"` (default `all`); `task` stays for a single dispatch; `task_id` hands a crew
chat's board item to one helper.

- **One approval.** The approval card lists every helper with its brief, tools and limits. The tool
  keeps its `CHAT_SCOPE_ONLY` floor; "Allow in this chat" is the strongest grant.
- **Parallel lanes.** Each helper is a normal run in its own child chat, started together. Admission
  uses the same mutex and caps as single runs: helpers over the cap wait as **Queued**, they are
  not rejected. A `local:` model gets one provider slot; remote models get the cap.
- **A single join.** Foreground: the call waits for the crew (`awaitAll`) inside the 15-minute
  envelope and returns one envelope. Background: the call returns at once, and the **last** helper
  to finish posts **one** parent message with one `SubAgentResult` part per helper (an atomic
  latch). One wake instead of N.
- **The envelope.** `{team, status, members:[{id, agent, status, result, error, steps, tools_used,
  tokens, seconds}], note}`. Each `result` is capped at `min(6 KB, 28 KB / N)` with the in-band
  marker; the note points at `subagent_get(id)` for the full text. `tools_used` ("searched 3, read
  4") lets the lead spot a helper that claims sources it never read.
- **The child** runs as the crew member: its persona in the system prompt (stable per member, so
  its runs share a cache prefix), its model, memory per the seat. The lead always writes the brief;
  the child does not see the parent chat.
- **Stop.** Stop on the parent takes the whole crew. Each helper row has its own Stop; the rest
  carry on and the join reports `CANCELLED (stopped by you)`.

**Cache.** The crew appears only in the `subagent_dispatch` description and its `agent` parameter,
in roster order, with no live data. There is no roster block in the system prompt. A lead with
seats keeps `subagent_dispatch` (and, while a 1:1 crew task runs, `room_task` and `room_board`) in
its core tools, out of `tool_search`.

### Caps

| Scope | Cap |
|---|---|
| Helpers per call | `tasks` ≤ 6 |
| Running at once | per assistant `maxConcurrentSubAgents` (default 3, 1-8); all assistants 30 |
| Per helper | `maxTrips` (default 12, max 30), `timeoutSeconds` (default 300, max 1800), `maxTokensPerRun` |
| Per day | 5M helper tokens, plus $3 (`DAILY_USD_BUDGET`) on pay-per-token models; sign-ins and on-phone models count tokens only (`SubAgentBudget`). A run log that cannot be read refuses dispatch (`budget_unknown`). |
| In a crew chat | a helper's spend counts in the crew chat's daily budget too (`SubAgentSpend`, booked once per run); over it, dispatch is refused `crew_budget` unless he chose "Carry on anyway" |
| Depth | 1: a child can never dispatch |

### Consent

`@Name` in **his latest message** is both a hint and consent for a dispatch to that crew member
(`ownerAskedToDelegate`, modelled on `ownerAskedToRemember`). Only seat names count, only his own
message counts (never tool output or a web page), and outside text arriving in the same turn
cancels it. A seat set to "only when I @mention it" is refused unless his last message names it,
with or without `@` (`CrewSeats.onlyWhenNamedRefusal`); a crew task he started ("Crew task: …") is
his consent for the crew to work.

### The live card

`SubAgentLive` (`subagent/SubAgentLive.kt`) is a `StateFlow<Map<runId, MemberLive>>` the engine
publishes from each child chat (sampled), released in `finally`. The in-chat card follows its own
`parentToolCallId`; the side panel's row follows `agentId`; a crew task's item follows its run id.

- **Placement.** Once approved, the card is a content block, never folded into "Worked through N
  steps". While approval is pending it stays in the steps, where the approval card is.
- **Header.** "Crew · 2 working, 1 queued · 0:42 · 18k tokens · $0.004 · Stop all".
- **Rows.** Face and name, a state chip (`MemberState`: Queued, Thinking, "Searching the web",
  Writing, Done, Failed, Stopped, Needs you), plan progress or step count, a line or two of live
  text, elapsed time, Stop, and Open.
- **Done.** Each row folds to its first sentence plus Open. A background crew's join message
  renders as the same compact card. A face named in an old transcript (a library agent's run) is
  found wherever its seat is now.
- **Fallback.** After the live entry is gone (LRU, process death) the card reads the registry, then
  the ledger plus the child chat.

### Read-only transcripts and retention

Open goes to the helper's child chat, a normal chat, in **log mode**: a bar ("<Name>'s work for
'<parent title>' · Back") replaces the composer, because typing into a live headless child would
race the engine and run under the child's auto-approve. `[Sub-agent] ` chats are hidden from the
drawer's Recents.

The nightly maintenance worker runs `pruneFinishedSubAgentChats`: candidates are `[Sub-agent] …`
chats and any chat the registry knows as a run's child; pinned and locked chats, crew chats and the
chat of any run still pending, running, generating or headless are kept; the rest go once last
touched 14 days ago, each re-checked right before, through `ChatService.deleteConversation`.

### Safety rules

- **Unattended-only tools.** Children are headless and never ask. The tool scope drops every
  `ALWAYS_ASK`, `NO_ALWAYS_ALLOW`, `UNATTENDED_FORBIDDEN` and `mcp__*` tool
  (`SubAgentToolScopes`), and the sheet offers only tools that can run unattended.
- **No screen tools.** `DeviceLock.SCREEN_TOOLS` are never offered; a helper cannot drive the phone.
- **Web reads are a grant.** `readsWeb` allows GET reads only, and never together with a
  `PRIVATE_READS` tool in the same child.
- **Termux, pre-approved only** (RT-T): `termux_run_command` in shell-line mode, only for a command
  the dispatching chat's own live grants cover, decided by the main chat's own rules with YOLO left
  out; anything else is refused with one line and no card.
- **Resume re-applies scopes** before sending "continue" into a child after process death.
- **No owner style from briefs.** Briefs are app-origin turns; `StyleTracker` does not record them.
- **A deleted crew member.** A seat that runs as a deleted assistant fails loudly at dispatch, and
  Doctor's Crews row names it.

## Crew chats

A crew chat is an ordinary chat whose transcript carries per-turn speakers and whose replies are
scheduled instead of implicit. The same `Conversation` row gains a roster and a `RoomConfig`, each
assistant turn records who produced it, and a round decides who answers, in what order. It should
read like a group chat with friends: whoever he talks to answers, the others chime in when they
have something, and nobody follows a script.

### What a crew chat is made of

| Piece | Field / type | Meaning |
|---|---|---|
| Roster | `Conversation.participants` + `roomHostId` | the lead first; the lead answers first when nobody in particular is meant |
| Mode | `Conversation.roomMode` | `none` is a plain chat; any other stored value (`mention`, `host_invites`, `open_floor`, `panel`) is a crew chat, and which one no longer changes anything |
| Kind | `RoomConfig.kind` (`RoomKind`) | talk-only (`social`, the default) or work mode (`work`) |
| Settings | `Conversation.roomConfig` (`RoomConfig`) | voices, per-member models in this chat, daily cap, agent talk, purpose, standup hour, crew task, minutes, standing, today's spend |
| Speaker | `UIMessage.speakerId` | which assistant produced that turn; null for older messages and his turns |
| Pass | `UIMessage.stopReason = "room_passed"` | a member that took its turn and stayed quiet; carries no text |

Members are `(lead) + participants`; any assistant can be one, a crew member or not. A chat
becomes a crew chat with "Bring the crew in" or by adding a second assistant (cap
`RoomScheduler.MAX_MEMBERS` = 6). "End crew chat" sets the mode back to `none` and keeps every
message, speaker tag and pass marker. A deleted assistant is pruned when the next round starts.

Stored crew chats keep decoding: `RoomConfig` keeps every field it ever had, including the older
`parallel`, `leadFirst`, `smartPick` and `reactRound` switches, which are stored and read by
nothing (an aside no longer copies them). One unreadable value would reset the whole config, so no
field changes type and no stored enum name goes away (`RoomConfigLegacyDecodeTest`). Old
transcripts still project and render as they were (`RoomOldTranscriptTest`).

### Who answers: hard rules, then the router

An owner message is first read by the **hard rules** (`RoomRouter.hardRule`, `RoomInTurn.plan`),
without any model call:

- a **whisper** goes to its member alone (a whisper to a member who left goes to nobody);
- **"Hear X out"** goes to X first (see "The kept extras");
- a plain **acknowledgement** ("thanks", "ok 👍") wakes nobody: a heart goes on the reply it thanks
  for, unless the last member asked him a question, which the "ok" then answers;
- a **swipe-reply** to one member's message goes to that member (plus anyone he @named), and only
  them;
- **@everyone** or **"Decide:"** wakes every member, each answering blind;
- **@Name** wakes those members, and only them;
- with **today's budget used up**, the lead answers alone;
- a blank message, or a crew chat of one, needs no reading.

Anything else goes to the **router** (`RoomRouter`): one short JSON call on the quick model
(`roomQuickModel`: the fast model when one is set, else the lead's own model) with a 4 s limit,
answering `{"to": [names], "everyone": bool, "greeting": bool}`. A member set to "only when named"
is put in `to` only when he names it. The call goes through `generateBackgroundText` (source
`room_route`), so its price lands in the crew chat's spend. A timeout, a failure or an unreadable
answer falls back to "everyone may answer" (`RoomRouter.EVERYONE_MAY_ANSWER`).

### The in-turn round

Every crew chat answers through one engine (`RoomInTurn`, run by `ChatRoomParallel` on
`RoomRoundEngine`), one member at a time:

1. the members the router read (or he @named) answer first, in that order;
2. for an unaddressed message the lead answers first; a hello or goodbye to the group wakes every
   voiced member (`WakeReason.WAVE`);
3. then every other voiced member takes its own turn (`WakeReason.CHIME`), least recently spoken
   first, each having read everything said so far, each free to stay quiet. After an @name or a
   swipe-reply only the members he chose answer.

Between turns: a member stopped, or waiting on his OK, ends the round; when nobody has answered him
yet, the next member answers first instead; a reply that asks a waiting member by name moves that
member up (`WakeReason.ADDRESSED`); a quick agreement or an emoji lands as a reaction. Voices
(`RoomVoice`): only when named, quiet, normal, chatty. **The owner wins:** a new message drops the
members still waiting; members already writing finish.

### Hand-offs after the round

A reply that hands work to a colleague starts a hand-off (`RoomHop`) when agent talk is on: an
`@Name` opening its sentence, a question mark in the name's sentence, or a bare name followed by a
comma. Work mode allows `RoomConfig.MAX_HOPS` = 3 per owner message, then offers "Let them
continue" or "Stop here"; talk-only allows `RoomConfig.SOCIAL_HOPS` = 2 and never asks.

### Staying quiet: room_pass and the PASS word

Every turn of a crew chat with two or more members offers **`room_pass`** (`RoomTools`), so the
member's tool list (and the cached prefix) stays the same from turn to turn. It takes one optional
emoji in `react`, reads and changes nothing (`READ_ONLY`, on the others' safe list) and is always
exposed (`ROOM_TOOL_NAMES`). `GenerationLoop` ends the turn right after the step that ran it:

- no emoji: the member stays quiet, recorded as a pass;
- an emoji: a reaction on the message it answers;
- any other tool in the turn: the turn posts as usual.

Turns he asked for (named, replied to, Decide, a crew task's final step) say "Do not call
room_pass." For models without tools, a reply that is only the word `PASS` is silence where the
turn may stay quiet, and an uppercase `PASS` everywhere; `REACT 👍` is read as a reaction. A pass is
an assistant message with `stopReason = "room_passed"` and no parts: the transcript renders a muted
chip ("Rex passed"), and projection drops it for every provider (an empty assistant turn is a hard
400 on Anthropic and Gemini). Words a member writes while it might still pass are held for 16
characters (`RoomVisibility`).

### The kept extras

- **Hear X out.** In work mode, when one member stands alone against the others, the closing line
  offers "Hear X out": X makes its case first (`WakeReason.HEAR_OUT`), then each other member
  answers it once (`HEAR_OUT_REPLY`). A 👍 on the case means "convinced".
- **The dissent mark** (`RoomDissent`), from the standing card and older push-back stances.
- **The mind-change trail.** A reply that changes its mind opens with `CHANGED:`, shown as "Rex
  changed their mind · was: …" (`RoomMindChange`); a tap reads once what changed it.
- **The "agrees" labels.** In work mode a reply that only repeats one already shown folds into "Rex
  agrees", with how it came about (`RoomIndependence`). Talk-only never folds.

### Talk-only and work mode

The kind is his pick, stored on the crew chat (`RoomConfig.kind`): the new-crew-chat sheet defaults
to talk-only, a one-tap template starts in work mode, and the Members tab's "Work mode" switch
changes it. A crew chat saved before the kind was stored keeps the kind its purpose gave it then
(`legacyRoomKind`). A crew task carries its work tools while it runs whatever the kind
(`carriesWork`).

| | Talk-only | Work mode |
|---|---|---|
| Feel | a group chat: greetings, banter, "is typing…" | a meeting with a board |
| Composer chips | Everyone · Whisper | Everyone · Decide · Whisper · Crew task |
| To-line | none | who answers by the hard rules, else "Whoever has something to add" |
| Board, claims, crew-task tools | no | yes |
| Crew tasks | never started: "Crew task: …" is answered as talk, and the composer says so before he sends it | yes |
| Closing line, standing card, split check | no | yes |
| Folding into "agrees" | never | near-copies fold |
| Hand-offs per message | 2, never asks | 3, then Let them continue |
| Default daily cap | $1.00 | $0.50 |

### Mention syntax

`@Name` is parsed out of the text by scanning, not by a regex: names are user-authored and
Kotlin's `\b` is ASCII-only, so `@Şəbnəm` and `@İlqar` would never match with a word boundary.
Names match longest-first, so `Writer Bot` wins over `Writer`. `@everyone` (or `@all`) wakes the
whole crew chat. `RoomMention.namesLoosely` is the same scan with the `@` optional, for "only when
named".

### Whispers

A whisper is an owner message for one member only (`RoomTurn` reason `whisper`). Only that member
sees it and its answer (`RoomProjection.whisperFor`). A whisper round feeds no title, no memories
or commitments, and stays out of the search index. A whisper to a member who has left is answered
by nobody; a swipe-reply never disarms an armed whisper.

### Daily budget

`dailyCapUsd` (default $0.50 in work mode, twice that talk-only until he picks one; 0 = no cap).
Today's spend (`RoomSpend`) adds, through `ChatRoomParallel.recordSpend`, every turn the crew chat
runs (rounds, resumed turns, regenerate, "ask as"), every app helper call tagged with it (router,
memory checks, standing, split check, minutes, title, extraction, compaction: `HelperSpend.sink`),
and every crew helper run it started (`SubAgentSpend`). A member on a model with no price has a
token allowance instead (`DAILY_TOKEN_CAP`, 400k per $0.50). Over either limit the lead answers
alone; "Everyone, just this once" lifts it for one round. A 1:1 chat has no crew budget; the global
helper caps apply.

### Morning standup, minutes and sum up

With a `standupHour`, `RoomStandupWorker` posts "Morning standup." once a day within 4 hours of
that hour, only when the crew chat is calm; the hourly check is armed only while some crew chat has
a standup set. The day's minutes are written by the fast model once the chat has been quiet a
moment after a round (never after a whisper round), and shown on the Today page. "Sum up" runs the
lead once as a `PANEL_SYNTHESIS` turn over the newest round where two or more spoke, at most three
lines.

After a round, one extraction reads it with every speaker labelled and only his lines as a source,
and writes to the shared pool (see [memory-model.md](memory-model.md#crew-chats)). Quality is
measured by the opt-in bench in [rooms-evals.md](rooms-evals.md).

### Claims list

`room_claims` (table `room_claims`) keeps a discussion's facts out of prose: a member states a
claim with its source, a colleague backs it or disputes it with a reason, and the crew chat records
decisions. Each wake's cue carries the list next to the board (decisions first, then disputes, at
most 8 rows). A member cannot back or dispute its own claim; the owner can take any row off from
the sheet's Board tab. At most 40 live rows.

### Telegram

A crew chat can be bound to the Telegram bot; the owner is right there, with approval prompts.
Only unattended senders (cron, helpers, workflows) never fan out (`RoomScheduler.shouldRun`). A
Telegram message waits for its own turn and relays only that turn's replies; helpers are never
relayed. A 1:1 crew task runs in the app only.

### Prompt layout (why a crew chat does not poison the cache)

1. **Preamble** (`RoomPreamble`): composition, provenance, the `[Name]` convention and the rules,
   stable per crew chat and speaker, in the cacheable system prefix.
2. **Cue**: why this member was woken, per wake, in a synthetic trailing user turn.

A crew chat request always ends on a user turn. A reply that starts writing as another member
(`Rex: ...`) is cut there (`RoomSpeakerCut`). A 1:1 chat gets neither slot, except the crew task
cue of a 1:1 crew task, which rides as a hidden user turn and is never written to the chat.

### Saving while members stream, guards and limits

- Crew work that changes one field saves with `updateConversationState` + `persistLiveState`; a
  killed round saves every unfinished reply as `interrupted`, so each offers Continue.
- Regenerating a member's answer adds a version in place; regenerating at his message re-runs the
  round.
- A parked tool approval ends the round; his OK resumes that member.
- A roster edit changes the live session first, then writes through.
- Cap 6 members (2–3 read best on a phone); a member with a blank name is not mentionable; a crew
  chat can't be a cron target; Termux job results go to the lead.

### Decide

A message that starts "Decide:" goes to every member. Each answers blind with a choice, a
confidence and one reason; the crew chat shows a tally card. His pick goes to the journal with a
check-by date.

## Crew tasks

A crew task (`RoomTaskFlow`, driven by `ChatRoomTeamTask`) starts with "Crew task: …" (the "Crew
task" chip arms it; "Team task:" still works). The lead plans items on the board (`room_task`),
the crew works them in steps, the lead checks (a check spends a turn; the cap is 8 turns), a crew
member reviews, and the lead answers with proof marks on each cited item.

- **Hybrid steps.** An item runs as a helper only when the lead wrote `kind: "read"`, the task
  began after B7 (`helpers`), its assignee is one of the lead's working seats, and he is there (not
  someone else's turn, not a turn the app wrote, not unattended). The step's helpers run as one
  foreground crew, each item claimed for its run first; their runs settle the items, and their
  evidence comes from the runs. Everything else is an attended turn, with approvals. A refused
  helper runs attended in the same step; an item that cannot start is blocked and asks him.
- **In a 1:1 chat with a lead** the task lives in the chat's own `roomConfig.teamTask`; every
  visible turn is the lead's, act items included; the review runs as a read helper; there is no
  crew budget and no "Part of the task, or just chat?" question. The card and the chip show there
  as in a crew chat.
- **Talk-only crew chats** never start one (above); a task already running finishes.
- **Stop** ends it; a new owner message pauses it at the next step and then carries it on.
