# Research test bench

`ResearchLiveEval` (`app/src/test/java/me/rerere/rikkahub/eval/research/`) runs the real
`DeepResearchEngine` over 55 fixed questions and grades every report. It is not part of the
gate: `app/build.gradle.kts` excludes it unless Gradle runs with `-PresearchEval`.

## Questions

| Set | n | What it tests | Source |
|---|---|---|---|
| FRAMES | 20 | multi-hop questions answerable from named Wikipedia pages | `google/frames-benchmark` (Apache-2.0) |
| Seal-0 | 20 | questions where search results conflict or mislead; only "never-changing" answers, so gold answers do not go stale | `vtllms/sealqa` (Apache-2.0; its canary travels with each row) |
| Own | 15 | open questions with 8 yes/no checklist items each | written for this app; edit freely |

Files: `app/src/test/resources/research-eval/*.jsonl`.

## Page pool

Free search from the development PC is partly blocked (DuckDuckGo answers with a bot challenge,
Bing soft-blocks short queries), which would swamp any comparison. So the bench works like
fixed-corpus benchmarks (BrowseComp-Plus):

- `mode=record` runs live and stores every search result and page per question, plus the pages
  the public sets name as each question's sources.
- `mode=replay` never touches the web: every query is answered by BM25 over that question's pool.
  Engine versions are compared on identical evidence.

The pool lives in `.hermes/research-eval/corpus/` at the repo root (gitignored). It used to sit
under `app/build/`, where a clean deleted it. `research.eval.dir` overrides the folder. Changes to
retrieval itself (phase 2) are measured with a fresh `record` run.

## Scores

The configured model grades (deepseek-flash today):

- **Correct / Not attempted** - the report's `## Answer` against the gold answer.
- **Cited sentences supported** - up to 10 cited sentences per report, each judged against the
  best-matching passages of the page it cites; "+ partial" adds partly supported ones.
- **Uncited sentences** - share of argued sentences (6+ words) with no citation.
- **Rubric** - checklist items passed on the open questions.

Judging and research use the same model family, so treat differences under ~5 points as noise.

## Running it

1. Put the provider in `research-eval.local.properties` at the repo root (gitignored):
   `research.eval.baseUrl`, `research.eval.apiKey`, `research.eval.model`; optional
   `research.eval.judgeModel`.
2. `./gradlew :app:testFullDebugUnitTest --tests "*ResearchLiveEval" -PresearchEval -Presearch.eval.label=<name> -Presearch.eval.mode=replay`
   (`mode=record` to rebuild the pool; `research.eval.limit`, `.sets`, `.concurrency` narrow a run).
3. Results: `.hermes/research-eval/<label>-<time>.md` and `.json`; reports per question in
   `reports/<label>/`.

## Results (fixed pool, deepseek-flash, 55 questions)

| Run | Correct | Not attempted | Cited sentences supported | + partial | Uncited | Rubric | Failed runs |
|---|---|---|---|---|---|---|---|
| live web, today's engine (2026-11-01) | 12% | 77% | 46% | 68% | 32% | 7% | 23 |
| baseline: today's engine (2026-11-02) | 25% | 62% | 58% | 84% | 23% | 15% | 25 |
| reply limits fixed (16k report / 4k plan) | 40% | 27% | 61% | 82% | 22% | 13% | 7 |
| + passages (best passages, not page tops) | 37% | 40% | 55% | 82% | 18% | 20% | 7 |
| + facts v1 (quoted facts → fact writer → claim check) | 27% | 40% | 70% | 83% | 12% | 14% | 7 |
| + facts v2 (opening passage kept, derived answers allowed, gaps marked) | 50% | 17% | 67% | 82% | 20% | 25% | 7 |

The live-web row was graded before the grader's reply limit was raised, so it understates.
Most baseline failures (18 of 25) were the reply-limit bug: thinking models spent the 4,096-token
report allowance on reasoning and returned an empty report, and a 512-token plan call cut the
sub-question list mid-array. The 7 remaining failures are open questions whose pool is empty
(live search from this PC found nothing and they have no named sources).

Facts v1 grounded better but refused to answer when one step of a multi-hop chain was missing
("the state cannot be determined"). v2 lets the writer combine facts (dates, comparisons,
rankings) and fill a single missing step from general knowledge, visibly marked "not verified in
sources" (19 of 48 reports used it; those sentences count as uncited). Engine-side claim check in
v2: 191 claims checked, 136 supported, 42 narrowed, 13 removed. Average run time rose from ~32 s
to ~77 s on the bench (extraction and checking are extra model calls).

Page limits raised (10 standard / 20 deep, from 8 / 12), checked on 20 questions (10 FRAMES +
10 Seal-0) against facts v2 on the same questions: correct 55% -> 60%, not attempted 10% -> 5%,
cited sentences supported 72% -> 75%, pages read 6.5 -> 7.4, run time 102 s -> 124 s.

Claim graph against the fact-gap search it replaced (2026-11-08, same 20 questions, replay;
the claim graph had gone in without a bench run):

| Run | Correct | Not attempted | Cited sentences supported | + partial | Uncited | Pages read | Avg s | Failed runs |
|---|---|---|---|---|---|---|---|---|
| fact-gap search | 60% | 5% | 67% | 85% | 14% | 7.5 | 147 | 0 |
| claim graph (kept) | 65% | 5% | 69% | 86% | 11% | 7.6 | 157 | 0 |

The claim graph kept the lead on every score at about 10 s more per run, so the switch was
removed. The margin is one question of twenty: it clears the 5-point bar, but treat it as a
tie that the claim graph did not lose, not as a measured gain.

## Live web (30 questions: 15 own + 15 FRAMES, deepseek-flash)

| Run | Correct (FRAMES) | Not attempted | Cited sentences supported | + partial | Uncited | Rubric (own) | Pages read | Avg s | Failed runs |
|---|---|---|---|---|---|---|---|---|---|
| Phase 1 engine (2026-11-02) | 0% | 100% | 41% | 83% | 28% | 6% | 0.8 | 11 | 26 |
| + Yahoo, two engines per query, specialist sources, English plan (2026-11-02) | 80% | 6% | 73% | 92% | 11% | 95% | 14.2 | 197 | 1 |

Phase 1's failures were searches that found nothing (`no_sources`). They were first put down to
DuckDuckGo's 202 challenge and to Bing returning no result containers. The real cause, found on
2026-11-06 and fixed on 2026-11-07 (D16): from 2026-10-18 both requests set `Accept-Encoding`
by hand, so OkHttp passed the gzip bytes through undecoded and the parsers saw no results. Both
rows were measured with DuckDuckGo and Bing dead; the gain in the second row comes from Yahoo
answering beside them. A re-run after the fix was stopped at 4 of 20 questions to free the build:
all 4 succeeded and 26 of 26 live searches returned results. The one remaining failure is a report-writing failure
(FRAMES-145). Engine-side claim check: 268 checked, 192 supported, 72 narrowed, 4 removed.

## Deep research as a team (2026-11-08, live web, 5 FRAMES questions, deepseek-flash)

Deep runs now work as a team: a lead plans one focus area per worker (4 here), the workers search,
screen and read in parallel, and follow-up rounds go after the weakest claims. Same five questions,
live search from the development PC, each mode in its own fresh pool (`mode=record`).

| Run | Correct | Not attempted | Cited sentences supported | + partial | Uncited | Pages read | Avg s | Failed |
|---|---|---|---|---|---|---|---|---|
| standard (one pipeline) | 60% | 20% | 75% | 79% | 27% | 13.2 | 172 | 0 |
| team of 4, 20-min budget | 100% | 0% | 68% | 92% | 3% | 39.2 | 288 | 0 |

The team found 181-249 pages per question and screened them, read 33-51 in full (48-80 tried; the
rest blocked or empty from this connection) and extracted 406 facts in all. Three of five runs
stopped after the first round because every claim was already settled, so most runs used about
half of the 80-page read budget. Five questions is a small sample: read the gap as "the team
answers more", not as an exact rate. Commands:
`-PresearchEval -Presearch.eval.mode=record -Presearch.eval.sets=frames -Presearch.eval.limit=5
-Presearch.eval.workers=4 -Presearch.eval.budgetMinutes=20 -Presearch.eval.dir=build/research-eval-team`
(the standard row without `workers`, in `build/research-eval-std`).

## Passage ranking spike (R2.6, no model calls)

69 long pages (more than 8 passages) from the recorded pool that contain a FRAMES/Seal-0 gold
answer verbatim; does a passage handed to the extractor contain it?

| Passages per page | Keyword (BM25) | Embedding model only | Both (RRF) |
|---|---|---|---|
| 8 | 80% | 83-86% | 84-86% |
| 10 | 83% | 87% | 88% |
| 12 | 90% | 90% | 91% |

Embedding models: bge-small-en-v1.5 and multilingual-e5-small (EmbeddingGemma is gated on
Hugging Face). Twelve keyword-ranked passages beat eight with an embedding model, so the
extractor now gets 12 and no on-phone embedding model was added.

## Round 2: answer check, relevance screens, no repeat searches, requirements (2026-11-09 to 11-10)

deepseek-flash, `mode=replay` on the recorded pool unless noted, so searches and pages are the
same in every row and only the model calls differ. Five or ten questions per set: a gap under
about 5 points is noise.

Research, 20 questions (`sets=frames,seal0 limit=10`):

| Run | Correct | Not attempted | Cited sentences supported | + partial | Uncited | Pages read | Avg s | Failed |
|---|---|---|---|---|---|---|---|---|
| before round 2 | 60% | 10% | 68% | 82% | 15% | 7.4 | 150 | 0 |
| + answer check, Research screen, no repeat searches | 60% | 5% | 67% | 85% | 13% | 7.1 | 179 | 0 |
| + room for thinking models (requirements and sections do not act here) | 65% | 10% | 63% | 79% | 13% | 7.0 | 255 | 0 |

Part A is kept: no loss, and FRAMES reached 80% correct in the last row. Runs got slower: about
30 s from Part A (the answer check, its searches and a second draft when a condition fails) and
about 75 s more once the short steps got room for thinking models (`cdbe5069`, which stopped
their truncated replies failing silently).

Screens, measured without the writer (does a page that gets read hold the gold answer?):

| Screen | Cases | Engine or trust order | Model screen |
|---|---|---|---|
| Search (`search_web`, 4 pages read of the results) | 29 searches | 25 | 19 |
| Research (10 pages read of all results) | 11 questions | 8 | 11 |

The Search screen was reverted; Research keeps its screen.

Requirements, 5 own questions with stated wishes (a table, a timeframe, a comparison) and rubric
items; before `mode=record` with the wishes in the question, after `mode=replay` passing them as
`instructions` (the replay reads fewer pages: only those recorded):

| Run | Cited sentences supported | + partial | Uncited | Rubric | Pages read | Avg s |
|---|---|---|---|---|---|---|
| wishes in the question | 68% | 96% | 17% | 80% | 11.8 | 389 |
| wishes as `instructions` | 82% | 96% | 5% | 80% | 7.0 | 380 |

Pairwise judge (more thorough and better supported, both orders): instructions better 2,
question text better 3. Kept: better sourcing, the rubric is unchanged.

Deep team of 4, 5 FRAMES questions (`workers=4`), sectioned writing off then on:

| Run | Correct | Not attempted | Cited sentences supported | + partial | Uncited | Pages read | Avg s | Failed |
|---|---|---|---|---|---|---|---|---|
| sections off | 80% | 0% | 76% | 89% | 19% | 8.0 | 218 | 0 |
| sections on | 80% | 20% | 52% | 80% | 5% | 8.0 | 207 | 0 |

Sectioned writing starts at 60 facts; these replays gathered 4-20 facts per question, so both
rows ran the same one-call writer and the gap between them (pairwise: off better 2, on better 0,
tie 3) is run-to-run noise. Sectioned writing is therefore off in the app until a bench with big
fact tables measures it: a live team pool (the 2026-11-08 team run extracted about 80 facts per
question) recorded once, then replayed with `sections=true` and without. An earlier attempt at
these two rows ran while the laptop slept and is void.

## SOTA program (2026-11-19 to 11-20)

Bench changes (W0.2): the model is marked Reasoning so the bench runs like the phone; record mode
fetches every search hit plus up to three in-page links per read page (pools of 60-150 pages, no
model calls); each question saves candidates, reads, facts and the answer, so a miss shows where
the gold was lost; `compareTo` pairs questions with a base run; results add answer-check,
requirements, skipped stages, timed-out batches, check coverage (checked over cited) and
misattribution.

| Run | Correct | Supported | Uncited | Check coverage | Avg s |
|---|---|---|---|---|---|
| sota-base (live record, 20 q) | 60% | 71% | 27% | 109% | 60 |
| base-replay (old code, same pool) | 50% | 70% | 21% | - | 28 |
| w1-replay (F1 + F2, same pool) | 55% | 66% | 17% | 99% | 171 |

W1 against base-replay: 4 questions fixed, 3 broken; the pairwise judge called it 1 better and
19 ties. The F1 "missing checks" came from the thinking-on bench, not the phone. The time cost is
F2's thinking on planning, gap queries, writing and the answer check: about six times slower for
a change within noise. That trade-off was the owner's call.

Settled on 2026-11-21 with paired replays on the same pool (the sota-base pages, 20 questions):

| Thinking at | Correct | Supported | Uncited | Avg s | Judge vs none |
|---|---|---|---|---|---|
| nowhere (base-replay) | 10/20 | 71% | 21% | 28 | - |
| planning only | 7/20 | 68% | 23% | 38 | 7-7 |
| planning + writing | 13/20 | 65% | 14% | 126 | 12-7 |
| planning, gap queries, writing, answer check (w1-replay) | 11/20 | 66% | 17% | 172 | 1-0 (19 ties) |

Kept: planning + writing. One of its 20 runs ended with no report because the thinking writer ran out
of time; the writer now gets 65% of its time to think and then writes the same prompt straight.
The live run at planning-only (sota-final, its own fresh pool) scored 55% correct, 63% supported, 71 s.
