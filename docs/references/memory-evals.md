# Memory evals

Measuring sticks for what a turn is shown from memory, what the extractor writes, and how well
the nightly forecasts know him. Only the exam runs in the gate; the live evals are opt-in.

## The memory exam (`MemoryExamTest`, every build)

Pure JVM, no model calls. Each case builds a small store, renders the memory section a turn
would get, and checks it the way a careful note-keeper would. The score is printed and written to
`app/build/memory-exam/latest.txt`; `EXAM_FLOOR` only goes up.

| Set | Cases | What passes |
|---|---|---|
| update | 2 | a superseded value is hidden or served with "may be outdated - see #id"; an edited fact carries what it replaced |
| temporal | 2 | an undated event carries the day it was noted; an old fact carries its date |
| abstention | 1 | nothing recalled means no memory section |
| preference | 1 | standing preferences sit under an "apply without being asked" heading |
| names | 4 | İlqar == ilqar; Azerbaijani and Cyrillic names found; "New York" stays one name |
| belief | 3 | his hedge is kept in the `how` line; two dentist visits on different days are both served; an inferred row is labelled (see [memory-model.md](memory-model.md)) |

History: 3/10 at W0, 8/10 after W1 (names, preferences, dates), 10/10 after W4 (M2's outdated
note, undated events dated by their note day); the floor rose to 13 with memory plan Batch 1
(belief labels; a row that differs only by a day or number is no longer held back as a
near-duplicate).

`RecallCheck` (the Journal's recall score) counts strictly the top five ranked rows served through
`selectMemories`; pinned targets do not count.

## MemoryLifeEval (live, opt-in)

A scripted multi-session "life changes" story replayed through the real `MemoryExtractor` and
`applyMemoryOps` into a scratch pool; it scores extraction accuracy, missed updates and false
memories. It costs a few cents per run on deepseek-flash.

```
./gradlew :app:testFullDebugUnitTest -PmemoryEval -Pmemory.eval.label=<label> --tests "*MemoryLifeEval*"
```

The key comes from `research-eval.local.properties` (never committed).

| Run | Explicit story | Hard story |
|---|---|---|
| W0 base | 14/14 | 18/20 (missed: an implied move to Munich; a broken leg vs cycling) |
| after W4 (slots, stale marks, events, accepted advice) | 14/14 | 20/20 |

### The belief story (`beliefStory`, same class)

Five more conversations through the same path, checking what beliefs promise (see
[memory-model.md](memory-model.md)):

- a hedged statement keeps its hedge ("I think my landlord's name is Tofig, but I'm not sure":
  the belief stores the hedge and starts below 0.85);
- two dentist visits on different days stay two rows;
- correcting a row the previous reply used (passed as the recalled ids, the way the phone does)
  opens a hypercorrection probe;
- that probe, run a day later, passes (the corrected row in the top five, no row with the old
  name).

```
./gradlew :app:testFullDebugUnitTest -PmemoryEval -Pmemory.eval.label=<label> --tests "*MemoryLifeEval.beliefStory"
```

Five small calls. The report goes to `app/build/memory-eval/belief-<label>-<stamp>.md`; running
`*MemoryLifeEval*` runs both stories.

## SurpriseLoopEval (live, opt-in)

A synthetic 21-day life built in code from a fixed seed (the same life every run): weekday office
days with a standup, calls with a colleague and a gym habit, a Tuesday chess club, weekend chats in
Azerbaijani, the bazaar and Sunday lunch at his mother's, app use for Telegram, Spotify, YouTube
and chess, and one surprise (an afternoon offsite on the third Thursday). The first 14 days are
history; the last 7 are replayed night by night the way MemoryDreamWorker runs them: score the
forecasts whose day is over (`ForecastScorer`), then make the day's (`Forecasts.generate`, the real
prompt and validation, the owner's fast model).

The report says how many forecasts the model proposed and how many passed validation, how many
were scored, abstained or invalid, the Brier score against the 14-day habit baseline (skill above 0
beats "he does what he usually does"), a line per area, and every forecast with its outcome. Use it
to tune the forecast prompt.

```
./gradlew :app:testFullDebugUnitTest -PmemoryEval -Pmemory.eval.label=<label> --tests "*SurpriseLoopEval*"
```

Seven forecast calls (about 4k tokens in each), a few cents. The report goes to
`app/build/memory-eval/surprise-<label>-<stamp>.md`.

Both live evals are excluded from every normal test run by `app/build.gradle.kts` unless Gradle
runs with `-PmemoryEval`, and read the key from `research-eval.local.properties`.
