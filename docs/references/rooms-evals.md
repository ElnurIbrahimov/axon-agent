# Room evals

A number that says whether a room change made rooms better. The scoring is tested in the gate
(`RoomBenchScoreTest`); the live bench (`RoomBenchEval`) is opt-in and never runs in the gate.
What the gate pins about room behaviour itself (the router, the in-turn order, room_pass, the kept
extras) lives in the unit and rig tests; see [rooms.md](rooms.md). No JVM test can judge how a
cue's wording lands with a real model: that is what this bench is for.

## RoomBenchEval (live, opt-in)

About 20 of his kinds of question (a trip choice, a money decision, a research critique, a
debugging question, "what do you all think", one in Azerbaijani...) go through four setups:

| Setup | What runs |
|---|---|
| one agent | the host alone, as a 1:1 chat (its persona, no room rules) |
| blind round | every member answers the same message without seeing the others (the @everyone cue, `EVERYONE`) |
| in turn | the room's own round: the host answers first (`HOST`), then each other member in turn reads everything shown so far and adds, disagrees, reacts or stays quiet (`CHIME`) |
| mixed-model room | the in-turn round with members on different models (only when two or more models are set) |

Three members (Juno hosts: plans and people; Rex: numbers and risks; Sage: research and
evidence). A judge from another model family reads each round and says, for every reply shown,
how many new ideas it adds, whether it mostly repeats an earlier reply and whether it disagrees
with one, then how useful the round was (1-10). Per setup the report gives:

- **repeat rate**: of the replies after the first in a round, the share that mostly repeat one;
- **new ideas per reply**;
- **disagreement rate**: of the replies after the first, the share that disagree with or correct one;
- **time to first word**: the median from send to the first visible text (the host's, or the
  fastest member's in a blind round);
- **cost per question**, and how many turns passed, reacted, were folded as near-copies by the
  room's own commit rules (`RoomCommit.decide`, as a work room folds), or failed.

What a member is sent is built by the production code: its persona plus the room preamble, then
the room's projected history and the wake's cue (`buildRoomPromptContext`, `buildWireMessages`).
In the in-turn setups a reply joins what the next member reads only when the room would show it.
Driving the real room engine (ChatService, the generation loop) from a JVM test is too heavy, so
the bench calls the providers directly and leaves out:

- the router: every question is treated as unaddressed, so the host answers first;
- tools, so `room_pass` is never offered: a member stays quiet with the `PASS` word the rules keep
  for models without tools, and reacts with `REACT 👍`;
- hand-offs after the round, memory recall and its relevance check, the 16-character hold before a
  bubble shows, and thinking (reasoning off).

Room chat turns get the 400-token chat cap; the one-agent answer and the host get 1,200.

### Running it

```
./gradlew :app:testFullDebugUnitTest -ProomEval -Proom.eval.label=<label> --tests "*RoomBenchEval*"
```

Settings come from `research-eval.local.properties` at the repo root (gitignored, never
committed); `-Proom.eval.<key>=<value>` overrides one for a run:

```
# The room's model (falls back to research.eval.model / baseUrl / apiKey)
room.eval.model.1.id=deepseek-chat
room.eval.model.1.baseUrl=https://api.deepseek.com/v1
room.eval.model.1.apiKey=...
room.eval.model.1.priceIn=0.28        # USD per million input tokens (optional; cost reads n/a without)
room.eval.model.1.priceOut=0.42       # USD per million output tokens
# More models for the mixed room: room.eval.model.2.*, up to room.eval.model.6.*
# The judge: required, and from another family than the members (the report flags the same family)
room.eval.judge.id=...
room.eval.judge.baseUrl=...
room.eval.judge.apiKey=...
# Optional
room.eval.questions=5                 # the first N questions only, for a quick run
room.eval.owner=Owner                 # how the owner is named in the room
```

Every endpoint is OpenAI-compatible (OpenRouter, or a vendor's own compatible endpoint). A full
run is about 200 member calls and 80 judge calls: roughly $1-2 with a cheap member model. The
in-turn setups call members one after another, so a run takes longer than parallel calls would.
The report goes to `app/build/room-eval/bench-<label>-<stamp>.md`: the table, then every question
with each setup's replies and the judge's marks.

No results are recorded here yet: add a row per run (label, models, the table's numbers) when one
is run.
