# Rooms — several assistants in one conversation

A room is an ordinary chat whose transcript carries per-turn speakers and whose replies are
scheduled instead of implicit. It is not a separate screen, store or conversation type: the same
`Conversation` row gains a roster and a `RoomConfig`, each assistant turn records who produced it,
and a round decides who answers next.

## What a room is made of

| Piece | Field / type | Meaning |
|---|---|---|
| Roster | `Conversation.participants` + `roomHostId` | host first; the host answers by default |
| Mode | `Conversation.roomMode` | `none` (a plain chat), `mention`, `host_invites`, `open_floor`, `panel` |
| Settings | `Conversation.roomConfig` (`RoomConfig`) | everyone-at-once on/off (`parallel`), voices, per-member models, daily cap, agent talk, purpose, standup hour, team task, minutes, today's spend |
| Speaker | `UIMessage.speakerId` | which assistant produced that turn; null for pre-rooms messages and user turns |
| Pass | `UIMessage.stopReason = "room_passed"` | a member that was asked and stayed silent; carries no text |

Membership is always derived as `members = (host) + participants`. A chat becomes a room by
adding a second assistant (cap `RoomScheduler.MAX_MEMBERS` = 6). A room ends by setting the mode
back to `none`, which keeps every message, speaker tag and pass marker. A deleted assistant is
pruned from the roster when the next round starts.

## Lead first (default, `parallel = true`, `leadFirst = true`)
Since 2026-11-24 a normal owner message gets one answer first, then the others react to it:
- **the lead** is the @named member, the member he replied to, or the host (or the quick pick's
  first choice when the host speaks only when named) - it answers alone;
- **chime-ins** (`WakeReason.CHIME`) wake when the lead's answer is final, read it, and add only
  what is new, disagree with a reason, react, or pass. Only an unaddressed message gets chime-ins:
  naming someone, or replying to one member, asks only them (and anyone else named);
- replies are generated in parallel but **revealed one at a time** (`RoomRevealQueue`); a reply that
  only repeats one already shown (lexical guards plus an embedding cosine) becomes the "agrees"
  reaction before it is ever drawn;
- `@everyone`, "Decide:" and Panel stay **blind**: everyone answers independently, as below;
- a quick new owner message cancels members that have not shown a word yet.

`leadFirst = false` (room settings) restores the blind wave for every message.

## Everyone at once (`leadFirst = false`, and votes)
`ChatRoomParallel` plans a wave (`RoomWavePlanner`) and runs it on `RoomRoundEngine`: every woken
member starts at once and nobody waits for anyone. Who answers an owner message:
1. a sub-agent's result goes back to the member that dispatched it (the result part records the
   requester); a Termux job's result goes to the host;
2. only an acknowledgement ("ok", "thanks"): nobody answers, and a heart goes on the last
   replies, unless the last agent asked a question;
3. a reply to one member's message: that member (plus anyone @named);
4. `@everyone`: everyone, and nobody passes. `@Name`: those members;
5. today's budget used up: the host alone;
6. otherwise every member whose voice is not "only when named", briefly, or passing.

Voices (`RoomVoice`): only when named, quiet (answers only with something new), normal, chatty.

After the wave, a reply that hands work to a colleague (`@Rex can you check Saturday?`) starts a
hand-off when agent talk is on, at most `RoomConfig.MAX_HOPS` = 3 per owner message. Hand-offs left
over at the limit are offered as "Let them continue". A member that passes with something to say
raises a hand; the owner can let it speak.

**The owner wins.** A new owner message drops the hand-offs and the members not yet started;
members already writing finish. This holds even when the message arrives while the wave is still
being prepared (`RoomRoundEngine` keeps an interrupt that comes before its round runs).

## One at a time (`parallel = false`)

| Mode | Replies per user message | Who speaks |
|---|---|---|
| `mention` | 1 | the members named with `@`, or the host when nobody is named |
| `host_invites` | up to 2 | the host, then one member the host names |
| `open_floor` | up to 3 (`MAX_WAKES_PER_ROUND`) | every member may answer, capped |
| `panel` | up to 3 | the same question to each member independently, then the host reconciles |

## Mention syntax
`@Name` is parsed out of the text by scanning, not by a regex: roster names are user-authored and
Kotlin's `\b` is ASCII-only, so `@Şəbnəm` and `@İlqar` would never match with a word boundary.
Names match longest-first, so `Writer Bot` wins over `Writer`. `@everyone` (or `@all`) wakes the
whole roster. The composer's `@` palette inserts a trailing space on purpose: a mention glued to
the next word (`@Writercheck`) does not parse.

## Whispers
A whisper is an owner message for one member only (`RoomTurn` reason `whisper`). Only that member
sees it and its answer (`RoomProjection.whisperFor`). A whisper round feeds nothing else:
- no title from its text;
- no memories or commitments;
- it stays out of the search index, so `conversation_search` (which runs for any member) can't
  find it.

A whisper to a member who has left the room is answered by nobody. It is never turned into a
public wave.

## Silence is a recorded outcome
A member that is woken and produces no text and no tool call is recorded as a **pass**: an
assistant message with `stopReason = "room_passed"` and no parts.
- The transcript renders it as a muted chip, not an empty bubble.
- The round strip counts it ("2 spoke · 1 passed").
- The provider never sees it: an empty assistant turn is a hard 400 on Anthropic and Gemini, so
  projection drops pass markers for every member.

## Daily budget
`dailyCapUsd` (default $0.50; 0 = no cap). Today's spend (`RoomSpend`) adds every turn the room
runs, through `ChatRoomParallel.recordSpend`:
- a round's turns;
- a resumed turn after an approval;
- a regenerate or "ask as";
- every turn of a room taking turns;
- every helper call tagged with the room (the pick, memory relevance checks, the standing, the
  split check, the minutes, the title, extraction, compaction): `generateBackgroundText` hands it
  to `HelperSpend.sink`, which adds its price and tokens (`RoomHelperSpend`). A helper never
  touches the unpriced members' token allowance.
  Embeddings are not booked anywhere and stay out.

A member on a model with no price (a sign-in or a local server) has a token allowance instead:
`DAILY_TOKEN_CAP` (400k) uncached tokens per $0.50 of the room's daily limit
(`RoomConfig.unpricedTokenAllowance`), counted only on its own replies (`RoomSpend.unpricedTokens`).
Raise limit raises it and No limit lifts it. Over either limit the host answers alone; "Everyone,
just this once" lifts it for one round.

## Morning standup and minutes
With a `standupHour`, `RoomStandupWorker` posts "Morning standup." once a day, within 4 hours of
that hour (`STANDUP_WINDOW_HOURS`), and only when the room is calm (no round running, no approval
waiting). Every member who speaks unasked posts a short update. The worker waits for its own turn
(a `TurnTicket`), not for "any job". The day's minutes are written by the fast model once the room has been
quiet a moment after a round (never after a whisper round), and shown on the Today page.

The worker's hourly check is armed only while some room has a standup set (locked rooms count,
`ConversationRepository.anyRoomStandup`): the app start schedules it then and cancels it otherwise
(`RoomStandupWorker.cancel`), so a phone with no standup is never woken for one. Switching a standup
on in a room's settings arms it at once (`RoomStandupWorker.armIfTurnedOn`, from
`ChatVM.updateRoomConfig`); switching the last one off takes effect at the next app start.

## Sum up and memory
"Sum up" (`ChatRoomOrchestrator.sumUp`, `ChatService.sumUpRoom`) runs the host once as a
`PANEL_SYNTHESIS` turn: it reads every answer of the newest round where two or more members spoke
(`RoomSumUp.anchorOf`) and writes at most three lines (agreed, disputed, waiting on him) as its own
message, recorded as "summary"; the line limit rides its turn as an owner note. It counts in the
room's spend like any turn, and a round already summed up is not summed again.

After a round, one extraction reads it with every speaker labelled and only his lines as a source,
and writes to the shared pool (see [memory-model.md](memory-model.md#rooms)). Quality is measured by
the opt-in bench in [rooms-evals.md](rooms-evals.md).

## Team tasks
A team task (`RoomTaskFlow`, run by `ChatRoomTeamTask`) is a sequence of short parallel rounds of
the members each step needs, with no hand-offs. A new owner message pauses it at the next step and
then carries it on; Stop ends it. The board is the `room_task` tool.

## Claims list
`room_claims` (table `room_claims`, v62) keeps a discussion's facts out of prose: a member states a
claim with its source, a colleague backs it or disputes it with a reason, and the room records
decisions. Each wake's cue carries the list next to the board (decisions first, then disputes, at
most 8 rows; `room_board` shows all). A member cannot back or dispute its own claim; only its
author withdraws it, and the owner can take any row off from the room sheet's Board tab. At most 40
live rows a room. The list is added to the cue; it does not shorten the history the members read.

## Telegram
A room can be bound to the Telegram bot. Telegram is not refused: the owner is right there, with
approval prompts. Only unattended senders (cron, sub-agents, workflows) never fan out
(`RoomScheduler.shouldRun`). A Telegram message waits for its own turn (`sendMessageForTurn`) and
relays only that turn's replies, even when it queued behind a round started in the app.

## Prompt layout (why a room does not poison the cache)
Two slots, deliberately separate:
1. **Preamble**: composition, provenance, the `[Name]` convention and the silence sentinel. It is
   stable per room and speaker, so it rides the cacheable system prefix.
2. **Cue**: why this member was woken and whether the round is closing. It changes per wake, so it
   rides a synthetic trailing user turn rather than the system prompt.

A room request always ends on a user turn. Every provider reads a transcript that ends on an
assistant message as a half-written turn to continue. A reply that starts writing as another
member (`Rex: ...`) is cut there (`RoomSpeakerCut`); a cut that dropped the invented turn's tool
calls finishes as `stop`. A 1:1 chat gets neither slot: its request is byte-identical to a build
without rooms.

## Saving while members stream
Several members write at once, so room work that changes one field (minutes, the split card, the
team task, the round's end, the standup) changes it with `updateConversationState` and saves with
`persistLiveState`. Saving "the live value" as a whole snapshot put a streaming member's older
text back. If the app is killed mid-round, every unfinished member reply of the round is saved
marked `interrupted`, so each offers Continue. Each new round, regenerate or approval resume
cancels the previous turn's background jobs (`beginMainGeneration`).

Regenerating one member's answer in an everyone-at-once room adds a version in place: the other
members' answers of that round stay. Regenerating at the owner's message still re-answers with the
first member only (R3.4, open).

## Guards
- **A parked tool approval ends the round.** The next member must not speak over a turn that is
  waiting on the owner.
- **A roster edit is session-first.** Edits change the live session (the flow the transcript
  renders from) and then write through, because a DB-only write is a silent no-op for a chat that
  has no row yet.

## Limits and known gaps
- Cap 6 members; 2–3 read best on a phone.
- A member with a blank display name is not mentionable (`@everyone` still reaches it).
- A room can't be a cron target.
- Termux job results go to the host, not the member that started the job.
- Speaker names survive compaction via a mandated attribution contract, but the deterministic tool
  digest does not yet separate peers.

## Decide (M7e, 2026-11-20)

A message that starts "Decide:" goes to every member. Each answers blind (no peer sees the
others first) with a choice, a confidence and one reason; the room shows a tally card. The
owner's pick goes to the journal with a check-by date, so the decision comes back for a "how did
it go?".
