# Rooms — several assistants in one conversation

A room is an ordinary chat whose transcript carries per-turn speakers and whose replies are
scheduled instead of implicit. It is not a separate screen, store or conversation type: the same
`Conversation` row gains a roster and a `RoomConfig`, each assistant turn records who produced it,
and a round decides who answers, in what order. A room should read like a group chat with
friends: whoever he talks to answers, the others chime in when they have something, and nobody
follows a script.

## What a room is made of

| Piece | Field / type | Meaning |
|---|---|---|
| Roster | `Conversation.participants` + `roomHostId` | host first; the host answers first when nobody in particular is meant |
| Mode | `Conversation.roomMode` | `none` is a plain chat; any other stored value (`mention`, `host_invites`, `open_floor`, `panel`) is a room, and which one no longer changes anything |
| Kind | `RoomConfig.kind` (`RoomKind`) | a chat room (`social`, the default) or a work room (`work`); see "Chat rooms and work rooms" |
| Settings | `Conversation.roomConfig` (`RoomConfig`) | voices, per-member models, daily cap, agent talk, purpose, standup hour, team task, minutes, standing, today's spend |
| Speaker | `UIMessage.speakerId` | which assistant produced that turn; null for pre-rooms messages and user turns |
| Pass | `UIMessage.stopReason = "room_passed"` | a member that took its turn and stayed quiet; carries no text |

Membership is always derived as `members = (host) + participants`. A chat becomes a room by
adding a second assistant (cap `RoomScheduler.MAX_MEMBERS` = 6). A room ends by setting the mode
back to `none`, which keeps every message, speaker tag and pass marker. A deleted assistant is
pruned from the roster when the next round starts.

Stored rooms keep decoding: `RoomConfig` keeps every field it ever had, including the older
`parallel`, `leadFirst`, `smartPick` and `reactRound` switches, which are stored and no longer
read or shown. `RoomConfig` has its own Json (unknown keys ignored, defaults not written), and one
unreadable value would reset the whole config, so no field changes type and no stored enum name
goes away (`RoomConfigLegacyDecodeTest`). Old transcripts (lead answers, chime-ins, comebacks,
folds, raised hands) still project and render as they were (`RoomOldTranscriptTest`).

## Who answers: hard rules, then the router

An owner message is first read by the **hard rules** (`RoomRouter.hardRule`, `RoomInTurn.plan`).
They decide without any model call:

- a **whisper** goes to its member alone (a whisper to a member who left goes to nobody);
- **"Hear X out"** goes to X first (see "The kept extras");
- a plain **acknowledgement** ("thanks", "ok 👍", "thanks Leoni") wakes nobody: a heart goes on the
  reply it thanks for, unless the last member asked him a question, which the "ok" then answers;
- a **swipe-reply** to one member's message goes to that member (plus anyone he @named), and only
  them: the others stay out;
- **@everyone** or **"Decide:"** wakes every member, each answering blind (no member reads the
  others first; Decide shows a tally card);
- **@Name** wakes those members, and only them;
- with **today's budget used up**, the host answers alone;
- a blank message, or a room of one, needs no reading.

Anything else goes to the **router** (`RoomRouter`): one short JSON call on the room's quick model
(`roomQuickModel`: the fast model when one is set, else the host's own model) with a 4 s limit. It
reads his message and the last few lines before it and answers
`{"to": [names], "everyone": bool, "greeting": bool}`: whom he is talking to (named anywhere,
spelled loosely, or the one he is plainly still talking with), whether he asks every member, and
whether it is a hello or goodbye to the group. A member set to "only when named" is put in `to`
only when he names it. The call goes through `generateBackgroundText` (source `room_route`), so its
price lands in the room's spend. While it runs the room shows "Picking who answers…". A timeout, a
failure, an unreadable answer or no model to ask all fall back to "everyone may answer"
(`RoomRouter.EVERYONE_MAY_ANSWER`): the host answers first and each other member, in its turn, may
stay quiet. The parser is tolerant: code fences, a single name instead of a list, any case, `@`, a
first name no other member has, or a member's id.

## The in-turn round

Every room answers through one engine (`RoomInTurn`, run by `ChatRoomParallel` on
`RoomRoundEngine`), one member at a time, the way a group chat goes. `RoomInTurn.plan` gives the
order:

1. the members the router read (or he @named) answer first, in that order;
2. for an unaddressed message the host answers first (a host that speaks only when named leaves it
   to the first member who speaks unasked); a hello or goodbye to the group wakes every voiced
   member (`WakeReason.WAVE`): in a chat room each says something back, in a work room only those
   with something to add; if nobody has by the last turn, the last member answers as the host would;
3. then every other voiced member takes its own turn (`WakeReason.CHIME`), least recently spoken
   first (ties keep the roster order), each having read everything said so far, each free to stay
   quiet. After an @name or a swipe-reply there are no such turns: only the members he chose
   answer.

`RoomTurnQueue` feeds the turns to the engine through `Hooks.nextPhase` as each one ends
(`RoomRoundEngine.MAX_PHASES` = `RoomScheduler.MAX_MEMBERS`; a round runs up to the roster size or
the planned turns, whichever is more). Between turns:

- a member stopped, or waiting on his OK, ends the round: nobody speaks over a parked approval;
- when nobody has answered him yet (the first stayed quiet, only reacted or failed), the next
  member answers first instead, as the host would, so he always gets an answer;
- a reply that asks a member still waiting by name ("Leonie, what do you think?") moves that member
  up to answer next (`WakeReason.ADDRESSED`) without spending a hand-off;
- a quick agreement or an emoji lands as a reaction on the first answer it read.

Voices (`RoomVoice`): only when named, quiet (answers only with something new), normal, chatty.

A round costs one router call plus about one model call per member, and its replies come in a row.

**The owner wins.** A new owner message drops the members still waiting; members already writing
finish. This holds even when the message arrives while the round is still being prepared
(`RoomRoundEngine` keeps an interrupt that comes before its round runs).

## Hand-offs after the round

A reply that hands work to a colleague starts a hand-off (`RoomHop`) when agent talk is on: an
`@Name` opening its sentence, a question mark in the name's sentence, or a bare name followed by a
comma ("Leonie, back me up"). "As @Rex said", "thanks @Rex" and "Rex checked the times." wake
nobody. A member who answered the question after reading it is not asked it again. A work room
allows `RoomConfig.MAX_HOPS` = 3 per owner message, then offers "Let them continue" or "Stop
here"; a chat room allows `RoomConfig.SOCIAL_HOPS` = 2 and never asks.

## Staying quiet: room_pass and the PASS word

Every turn of a room with two or more members offers the **`room_pass`** tool (`RoomTools`), whether
or not its cue lets the member stay quiet, so the member's tool list (and the cached prefix) stays
the same from turn to turn. It takes one optional emoji in `react`, reads and changes nothing
(`READ_ONLY`, on the others' safe list so bridged rooms can stay quiet) and is always exposed, even
with tool search on (`ROOM_TOOL_NAMES`). `GenerationLoop` ends the turn right after the step that
ran it, and the room reads the call (`RoomPass.call`, `RoomCommit.decide`):

- no emoji: the member stays quiet, recorded as a pass;
- an emoji: a reaction on the message it answers (the first answer, X's case, or his message);
- any other tool in the turn: the turn posts as usual.

Cues that let a member stay quiet ask for `room_pass`; turns he asked for (named, replied to,
Decide, a team task's final step) say "Do not call room_pass." The words stay as a fallback for
models without tools, read strictly (`RoomPass.isSilence`):

- where the turn may stay quiet, a reply that is only the word `PASS` (any case, closing punctuation
  allowed) is silence, and so is an uppercase `PASS` with one short line after it (`PASS: …`, the
  older raised hand, now a plain pass);
- elsewhere only an uppercase `PASS`, bare or with closing punctuation, is silence;
- "Pass - I'd rather not say", "Skip" and longer notes are someone talking and post.

`REACT 👍` is still read as a reaction. A room_pass call never shows while it streams (it reads as
thinking), and peers never read "(X used room pass)" (`RoomProjection`).

A pass is recorded as an assistant message with `stopReason = "room_passed"` and no parts:
- the transcript renders it as a muted chip ("Rex passed"), not an empty bubble;
- the provider never sees it: an empty assistant turn is a hard 400 on Anthropic and Gemini, so
  projection drops pass markers for every member.

Words a member writes while it might still pass are held for 16 characters (`RoomVisibility`); a
held reply shown at the end of its turn types in at reading pace (0.6 to 1.2 s, whole with reduced
motion).

## The kept extras

Four extras from the earlier design carry over onto the in-turn engine (his decision, 2026-12-07):

- **Hear X out.** In a work room, when one member stands alone against the others, the closing line
  offers "Hear X out". X makes its case in full first (`WakeReason.HEAR_OUT`); then each other
  member reads it and answers it once, in turn (`HEAR_OUT_REPLY`). If X's case fails, nobody else
  makes it. A 👍 (room_pass with the emoji, or REACT) on the case means "convinced".
- **The dissent mark.** The lone dissenter is read from the standing card (work rooms; written by
  `roomQuickModel`, the fast model else the host's own, after a round where two or more spoke) and from
  push-back stances already stored on older replies (`RoomDissent`); the reply and the round line
  carry the mark.
- **The mind-change trail.** A Hear X out reply that changes its mind opens with a `CHANGED:` line,
  stamped on the message (`RoomMindChange`) and shown as "Rex changed their mind · was: …"
  (`RoomMindChangeMark`); a tap reads once what changed it (`ChatRoomMindChange`).
- **The "agrees" labels.** In a work room a reply that only repeats one already shown folds before
  it is drawn (lexical guards plus an embedding cosine) into "Rex agrees", with how it came about:
  independently, after reading someone, or from the same source (`RoomIndependence`). A chat room
  never folds: two friends saying the same warm thing is chat.

## Chat rooms and work rooms

The kind is his pick, stored on the room (`RoomConfig.kind`): the new-room sheet defaults to a chat
room and stores what it shows, and the Members tab's "Work room" switch changes it. A room saved
before the kind was stored keeps the kind its purpose gave it then (`legacyRoomKind`, read by
`RoomConfig.kindOf()`), so an old work room never silently turns into a chat. A team task carries
its work tools while it runs whatever the kind (`carriesWork`).

| | Chat room | Work room |
|---|---|---|
| Feel | a group chat: greetings, banter, "is typing…" | a meeting with a board |
| Composer chips | Everyone · Whisper | Everyone · Decide · Whisper · Team task |
| To-line | none | who answers by the hard rules ("Rex, Juno", "Everyone answers", "No reply needed"), else "Whoever has something to add" |
| Board, claims, team-task tools | no | yes |
| Closing line, standing card, split check | no | yes |
| Folding into "agrees" | never | near-copies fold |
| Hand-offs per message | 2, never asks | 3, then Let them continue |
| Default daily cap | twice the work default ($1.00) | $0.50 |

A room saved with the older take-turns switch gets everything a room of its kind gets.

## Mention syntax
`@Name` is parsed out of the text by scanning, not by a regex: roster names are user-authored and
Kotlin's `\b` is ASCII-only, so `@Şəbnəm` and `@İlqar` would never match with a word boundary.
Names match longest-first, so `Writer Bot` wins over `Writer`. `@everyone` (or `@all`) wakes the
whole roster. The composer's `@` palette (rooms only, `roomMentionProvider`) inserts a trailing
space on purpose: a mention glued to the next word (`@Writercheck`) does not parse.

## Whispers
A whisper is an owner message for one member only (`RoomTurn` reason `whisper`). Only that member
sees it and its answer (`RoomProjection.whisperFor`). A whisper round feeds nothing else:
- no title from its text;
- no memories or commitments;
- it stays out of the search index, so `conversation_search` (which runs for any member) can't
  find it.

A whisper to a member who has left the room is answered by nobody. It is never turned into a
public round. A swipe-reply never disarms an armed whisper.

## Daily budget
`dailyCapUsd` (default $0.50 for a work room, twice that for a chat room until he picks one; 0 = no
cap). Today's spend (`RoomSpend`) adds every turn the room runs, through
`ChatRoomParallel.recordSpend`:
- a round's turns;
- a resumed turn after an approval;
- a regenerate or "ask as";
- every helper call tagged with the room (the router, memory relevance checks, the standing, the
  split check, the minutes, the title, extraction, compaction): `generateBackgroundText` hands it
  to `HelperSpend.sink`, which adds its price and tokens (`RoomHelperSpend`). A helper never
  touches the unpriced members' token allowance.
  Embeddings are not booked anywhere and stay out.

A member on a model with no price (a sign-in or a local server) has a token allowance instead:
`DAILY_TOKEN_CAP` (400k) uncached tokens per $0.50 of the room's daily limit
(`RoomConfig.unpricedTokenAllowance`), counted only on its own replies (`RoomSpend.unpricedTokens`).
Raise limit raises it and No limit lifts it. The round checks the live spend before each turn, so a
long round stops at the limit too. Over either limit the host answers alone; "Everyone, just this
once" lifts it for one round.

## Morning standup and minutes
With a `standupHour`, `RoomStandupWorker` posts "Morning standup." once a day, within 4 hours of
that hour (`STANDUP_WINDOW_HOURS`), and only when the room is calm (no round running, no approval
waiting). Every member who speaks unasked posts a short update, in turn but blind. The worker
waits for its own turn (a `TurnTicket`), not for "any job". The day's minutes are written by the
fast model once the room has been quiet a moment after a round (never after a whisper round), and
shown on the Today page.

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
A team task (`RoomTaskFlow`, run by `ChatRoomTeamTask`) is a sequence of short rounds of the
members each step needs, with no hand-offs. Every room checks for one before its round. A new owner
message pauses it at the next step and then carries it on; Stop ends it. The board is the
`room_task` tool.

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
1. **Preamble** (`RoomPreamble`): composition, provenance, the `[Name]` convention and the room's
   rules, including room_pass and the PASS fallback. It is stable per room and speaker, so it rides
   the cacheable system prefix.
2. **Cue**: why this member was woken (its `WakeReason`: answering first, its own turn after the
   first answer, a hello, a hand-off, Hear X out, Decide, a whisper...). It changes per wake, so it
   rides a synthetic trailing user turn rather than the system prompt. Chat-room cues name the
   writer and never say "he/him".

A room request always ends on a user turn. Every provider reads a transcript that ends on an
assistant message as a half-written turn to continue. A reply that starts writing as another
member (`Rex: ...`) is cut there (`RoomSpeakerCut`); a cut that dropped the invented turn's tool
calls finishes as `stop`. A 1:1 chat gets neither slot: its request is byte-identical to a build
without rooms.

## Saving while members stream
Room work that changes one field (minutes, the split card, the team task, the round's end, the
standup) changes it with `updateConversationState` and saves with `persistLiveState`. Saving "the
live value" as a whole snapshot put a streaming member's older text back. If the app is killed
mid-round, every unfinished member reply of the round is saved marked `interrupted`, so each
offers Continue. Each new round, regenerate or approval resume cancels the previous turn's
background jobs (`beginMainGeneration`).

Regenerating a member's answer adds a version in place: the other members' answers of that round
stay. A regenerated reply (or "ask as") that calls room_pass becomes a pass marker, its emoji on his
message. Regenerating at the owner's message re-runs the whole round, as a send does.

## Guards
- **A parked tool approval ends the round.** The next member must not speak over a turn that is
  waiting on the owner. His OK resumes that member (`ChatApprovalController`, `roomParallel.resume`).
- **A roster edit is session-first.** Edits change the live session (the flow the transcript
  renders from) and then write through, because a DB-only write is a silent no-op for a chat that
  has no row yet.

## Limits and known gaps
- Cap 6 members; 2–3 read best on a phone, and a full round is about as many turns as members.
- A member with a blank display name is not mentionable (`@everyone` still reaches it).
- A room can't be a cron target.
- Termux job results go to the host, not the member that started the job.
- In a bridged room the router reads a friend's lines under the owner's name.
- Speaker names survive compaction via a mandated attribution contract, but the deterministic tool
  digest does not yet separate peers.

## Decide (M7e, 2026-11-20)

A message that starts "Decide:" goes to every member. Each answers blind (no peer sees the
others first) with a choice, a confidence and one reason; the room shows a tally card. The
owner's pick goes to the journal with a check-by date, so the decision comes back for a "how did
it go?".
