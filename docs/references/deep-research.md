# Deep research

A `deep_research` tool that answers one question with a cited report instead of a
single search pass. It replaces the old pattern of the model chaining several
`web_search` + `web_fetch` calls by hand.

## Pipeline (`DeepResearchEngine`)

1. **Plan** — the fast model splits the question into up to 5 search queries, written in
   English plus one in the question's own language when it is not English, each tagged with
   the kind of source likely to hold the answer (`papers`, `health`, `code`, `tech` or
   `general`). Plain-string plans still parse; parsing failure falls back to the bare question.
2. **Fan out** — every query goes through the configured search chain and, in parallel, a
   second general engine from the user's list (Yahoo preferred; never Wikipedia or the
   primary), fused by reciprocal rank on canonical URLs, so one blocked engine no longer
   empties a search. A tagged query also asks the free specialist indexes for its kind
   (`search/.../vertical/VerticalSearch.kt`: OpenAlex for papers, Europe PMC + OpenAlex for
   health, Stack Overflow + GitHub for code, Hacker News for tech; per-host pacing, egress
   guard), merged by rank with its web results. Results are deduplicated by URL and ranked by
   trust (`.gov`/`.edu`/arxiv/pubmed/nature/science/wikipedia bonuses) and recency.
3. **Read** — when there are more candidates than pages to read, one fast call looks at the top
   40 (title, site, snippet) and picks the most relevant; its picks are read first, the
   trust-ranked rest after (no reply keeps the ranked order). The chosen sources are fetched in parallel through `PageReader`
   (HTML or PDF; mupdf handles the PDFs) with per-source timeouts; failures are
   recorded per source rather than aborting the run. A page that will not read is tried as a
   free open-access copy when its link carries a DOI (OpenAlex), then as the Internet
   Archive's closest snapshot (text prefixed `[Archived copy from <date>]`), then rendered on
   the phone (`ResearchReadFallbacks.kt`, `RenderReader`); the source keeps its own link and
   `read_via` says which copy was read. A direct read still running after 8 s gets the copies
   tried alongside it, and the first readable text wins. Rendered pages keep their paragraph
   breaks. A page without a charset in its header is decoded by its own `<meta charset>` (GBK,
   windows-1251 and the like). A page is read up to its first 24k characters.
4. **Evidence** (`ResearchEvidence.kt`) — for each read page the fast model sees the opening
   passage plus the passages that best match the question and sub-question (pages are cut into
   ~1,200-char passages, ranked with BM25 and fused by reciprocal rank; `ResearchPassages.kt`,
   `ResearchBm25.kt`) and returns facts with exact quotes (90 s per page, room for a thinking
   model; a timeout is logged). A fact is kept only when its quote occurs in the page; restated
   facts merge and remember the extra page, also when the table is full. Single letters count as
   words ("Vitamin C" and "Vitamin D" are different facts).
5. **Gaps** — the gap check sees the facts per sub-question and may return up to 3 queries;
   new pages go through steps 3-4. A round that adds fewer than 2 facts ends the rounds
   (standard: one round, `depth: "deep"`: two). A run never repeats a search: the follow-up
   prompts list what was already searched, and a proposed search that adds no new word to an
   earlier one (or nearly matches it) is dropped (`freshQueries`, `ResearchMemory.kt`); a round
   left with nothing new to search ends.
6. **Write** (`ResearchWriter.kt`) — one call writes the report from the fact table, citing
   `[F12]`; ids become `[citation,domain](id)` markers for the page(s) behind each fact. The
   writer commits to an answer, may combine facts (dates, comparisons, rankings) and marks a
   step filled from general knowledge as "not verified in sources". Section-by-section writing
   for Deep team runs with 60+ facts is built (`ResearchSections.kt`): an outline assigns facts
   to 2-8 sections, the answer and each section are written from only their facts (4 at a time),
   and the open questions list the claims that are disputed or rest on one source; any failure
   falls back to the one-call writer. It is off in the app (`sectionedWriting`): the bench's
   recorded questions never reach 60 facts, so it has not been measured (2026-11-10). The bench
   turns it on with `-Presearch.eval.sections=true`.
7. **Check claims** (`ResearchClaimCheck.kt`) — each cited sentence is checked against its
   quotes in batches of 10; only failing sentences change (narrowed or removed). The report ends
   with a one-line tally. Until the check has run, a draft is published (for a run cut short)
   only under the line "_Written but not yet checked against its sources._"; the check starts
   only with 60 s left (its own call limit).
8. **Check the answer** (`ResearchAnswerCheck.kt`) — one fast call splits the question into its
   conditions and settles each from the facts (met needs a fact behind it), names a
   better-fitting answer if there is one, and gives up to two searches. An open condition gets
   those searches (at most 4 new pages); a failed condition, a better answer or new facts get
   one more draft (for a sectioned report, only the answer is redone). The report ends with how
   many conditions were met and which stay open.
9. **Check the user's requirements** (`ResearchRequirements.kt`) — when the call carried
   `instructions`, one fast call lists the requirements and whether the report meets them; a
   missing piece (say, a comparison table) is written as its own section from the same facts,
   claim-checked and placed before the open questions. The report ends with the count.

If no fact survives (model failure, nothing readable), the writer fails, or less than 3 minutes
of budget remain, the original path runs instead: one synthesis call over each page's best
passages (36k chars total), then gap rounds that see titles, then a final synthesis.

An 8-minute wall-clock budget (`DEFAULT_TOTAL_BUDGET_MS`; 12 minutes with
`depth: "deep"` inline, 30 minutes in the background) bounds the whole run; over budget the
result is written as `partial` with whatever sources were read. Other statuses: `succeeded`,
`failed` (e.g. `budget_exceeded` before any source). A check skipped for lack of time is named
in one plain line at the end of the report ("Not checked, the run ran out of time: ..."), not
only in `skipped_stages`. A provider that refuses the calls (401/402/403: a bad key, no balance)
stops the run with `error: "provider_refused: <provider>: <message>"`; a 429 waits as asked
(Retry-After, 1-30 s, twice at most); a writer cut off by its reply limit is asked once more with
twice the room. A call cut by a timeout books its prompt's estimated tokens on the usage page.

## Deep runs as a team

`depth: "deep"` runs a team (`runTeam`): the lead splits the question into one focus area per
worker (4 by default, up to 12), the workers search, screen (up to 60 results each) and read
their areas at the same time, and follow-up rounds search the weakest claims until a round adds
fewer than 3 facts. Reads: 80 by default, up to 150. One area may hold at most its share of the
300-fact table (300 / workers), so the first worker to finish cannot fill it. A page is taken
only when a worker reads it: pages a screen passed over stay available to later rounds. The
writer, the sentence check and the answer check keep their time (8 minutes, at most half the
run) before searching starts.

Reply limits leave room for thinking models, which spend the allowance on reasoning before the
answer: 16k tokens for the report and for the answer and requirement checks (120 s), 12k for
plan, gap, claim-graph, follow-up and screening calls (90 s), 8k for extraction and claim checks.
At 4k (until 2026-11-10) a thinking model's reply was cut off mid-JSON and the step silently did
nothing: the claim graph came back in only 6-8 of 17 bench runs.
Quality is measured with the research test bench ([research-evals.md](research-evals.md)).

## Tool contract

`deep_research(question, max_sources?, depth?, instructions?, workers?)` — `instructions` is the
user's own wording of how they want the answer (format, length, scope, timeframe); it reaches
every step and the report is checked against it. `max_sources` defaults to 10 (20
with `depth: "deep"`) and is capped at 20 (floor 3). `depth` is `standard` (default)
or `deep` (two gap rounds, wider cap, 12-minute budget). Time-sensitive questions
('latest', 'this week', ...) automatically carry a recency filter through the search
chain (DuckDuckGo `df`, Bing `ez1`-`ez3`); evergreen questions send none. The tool
result JSON carries `status`, `report_md`, `sources[]`
(id/title/url/domain, plus up to 12 `quotes` the facts rest on), `claims`
(checked/supported/narrowed/removed), `answer_check` (conditions/met/unresolved),
`requirements` (count/met/added/unmet, when instructions were given), `facts` (count) and
`run_id`. The task is long-running: it is never batched
into parallel tool calls and never races other tools.

## Depth control (composer)

The composer's search button opens one picker: **Search**, **Research**, **Deep** (plus the
provider's own search where the model supports it). Search is the standing mode. Research and
Deep apply to the next message only: the message is sent tagged (`UIMessage.researchDepth`),
the button returns to Search, and `ResearchDepthTransformer` follows the tagged message with an
instruction to answer it with one `deep_research` call at that depth (the model still writes
the stand-alone question). Only the latest user message counts, so a follow-up is answered
normally; regenerating a tagged message runs the same depth again. The bubble shows the tag.

In Search mode, interactive `search_web` calls read the top 4 result pages in parallel (8 s
each, a real OkHttp call timeout) and add each page's 2 best passages for the query
(`items[].passages`, BM25 over `chunkPassages`), the top 4 in engine order. A model picking the
4 from titles and snippets was tried and measured worse on the bench's recorded searches: the
pages read held the answer 19 times of 29, against 25 for engine order (2026-11-10). Unattended
(headless) runs and the "Web fetch and extract" switch keep search caption-only.

## Background deep runs

A `depth: "deep"` call in an ordinary chat does not hold the turn (a deep run takes ~10
minutes). The tool writes the run row, enqueues `ResearchWorker` (unique work
`research-<run id>`, network required) and returns `{status: "running", background: true,
run_id}` at once; the model tells the user and the turn ends. The worker promotes itself to a
foreground service (its notification has **Stop**, which cancels the work), runs the same
`runPersistedResearch` as an inline call, then posts one assistant message into the chat - the
`deep_research` card with the final result plus the report text, so citation chips resolve and
follow-ups can build on it - after any reply still streaming there (waits up to 5 minutes), and
sends a "Research report ready" notification that opens the chat. The original card follows the
run row (`ResearchRunDao.observe`): stage and elapsed time, then "Report ready below"; its sheet
has Stop. Only the owner's Stop posts what the run found. A stop by the system (the network
dropped, the phone's limits) pauses the run: no chat message, a "Research paused" notification,
the row's stage `paused` (boot recovery leaves it alone). WorkManager runs it again (backoff from
30 s) and it resumes from its checkpoint (`research_checkpoint`, v61; `ResearchCheckpoint.kt`),
written whole after planning, after each round, when searching ends and when stopped: the plan,
the rounds done, every page read (never read again), every fact (ids kept) and the time used carry
over, and a resume gets the time left but at least the writer's and checks' 10 minutes. After 4
resumes it writes its report from what it has. A run whose every search came back empty is tried
again up to 3 times. The report is posted once per run, whatever the reruns. Checkpoints are
deleted when the run ends and swept after a week.

A run cut short (budget, cancel, a refused key) shows, best first: its report as last published,
else its facts as a cited digest, else the links it gathered (`ResearchPartials.kt`). Unattended (headless) and incognito conversations keep deep runs
inline; standard runs are always inline.

**Notes from the user.** Instructions added from the running card ("Add an instruction") live
in `ResearchNotes` (preferences, cleared when the run ends) and reach the engine through
`guidance`, which is re-read before planning, evidence extraction, each gap round and writing, so
an instruction added mid-run still shapes the report. (The plan card described here before has no
caller: `previewPlan` is unused, and a background run starts at once.)

## Persistence & UI

- Every run writes a `research_runs` row (status `running` → terminal) **before**
  the result is returned; the row survives process death and is updated again at
  completion (`ResearchRunEntity`/`ResearchRunDao`, AppDatabase v35).
- **Report reader** (`Screen.ResearchReport(runId)`, `ResearchReportPage`): opened by **Full
  report** on the chat card's sheet and in Research history. Report tab: contents (the `## `
  headings; tap scrolls), the report section by section with live citations; Sources tab: the
  numbered sources with site, date and how each was read. The header shows sources, status and
  the claims-verified count (parsed from the claim-check note). Share and **Save as Markdown**
  use `portableReport` (citation chips become `[n]`, a numbered source list is appended);
  **Save as PDF** prints `reportHtml` through Android's print dialog. **Verify with another
  model**: the chosen model checks each cited sentence against its sources' saved quotes
  (`secondOpinion`, the claim checker's S/P/U format, at most 40 sentences) and the card lists
  partly supported and unsupported sentences; sentences whose sources kept no quote are counted
  as unchecked. The report itself is not changed.
- **Citation taps** (chat replies, the report sheet, Research history) open `CitationSheet`, not
  the page: title, site, date, and the exact quotes the claim rests on (research facts' verified
  quotes, or a search result's page passages; the caption only when there is no quote, labelled
  as such). Each quote opens the page at that passage (`textFragmentUrl`, a `#:~:text=` link: the
  whole quote up to 10 words, otherwise its first five and last three words); "Open page" opens
  it plainly. Saved runs keep each source's quotes (`ResearchSource.quotes`) so history can show
  them after the read text is trimmed; the result JSON also carries each source's `published`.
- The chat renders a **report card** for the tool call: title from the question,
  status + source count summary, and a detail sheet with the rendered markdown
  report plus the source trail (`DeepResearchToolUI`).
- Runs also appear in **Agent activity** (kind `research`, metadata carries the
  question), so a run started in a conversation that was later closed is still
  findable.

## Consent / cost

Network reads go through the same egress guard as the other web tools; the model
calls run on the user's configured models (fast model for planning, extraction, gap and claim
checks, falling back to the chat side when it is missing or its provider is off; the
conversation model for writing). `deep_research` rides the same
`enableWebSearch` gate as the other search tools.

## Files & tests

- `data/ai/research/DeepResearchEngine.kt`, `ResearchModels.kt`
- `data/ai/net/PageReader.kt` (shared with `web_fetch`/`web_extract`)
- `data/ai/tools/ResearchTool.kt`; `data/db/entity/ResearchRunEntity.kt` (+ DAO)
- Tests: `DeepResearchEngineTest` (36, seam-first with fake complete/search/read),
  `ResearchToolTest`, `DeepResearchToolUITest`, `PageReaderTest`, and `ReconcilerStampedRestoreTest`
  (a restored backup gets the research table).

## Honesty, sources and speed (2026-11-19 to 11-20)

- **The check is honest (F1).** A failed or timed-out claim-check batch retries as two halves.
  Coverage is verdicts over cited sentences; a sentence without a verdict is labelled unchecked in
  the report and the tool envelope, and a report is only "checked" when its checks ran. A page that
  gave no facts gets one retry with six passages.
- **Reasoning per stage (F2).** Planning, gap queries, the writer and the answer check think at the
  research level; screening, extraction and the claim check do not. Requests go through
  `backgroundTextGenerationParams`, so a model's custom headers and body apply.
- **No fact ids in reports (F3).** Bare `F12` markers become citations.
- **The checker and writer see the quote's surroundings (R4).** Each fact keeps about 300
  characters either side; the claim check shows them, and the writer sees each fact's quote.
- **Re-cite before deleting (R5).** A claim its cited fact does not back is offered up to three
  other facts (BM25); the `R` verdict moves the citation instead of deleting the sentence.
- **search_web fuses the second engine (R8)**, as deep research already did.
- **Links inside pages (R6).** Gap rounds and the team lead are offered the read pages' article
  links; team workers take up to two more steps ("what is still missing: next query or DONE").
- **Premium (R9).** The inline card shows the live plan, counts and newest sources, then the draft
  "checking against sources"; standard runs extract each page as it lands; reports open with a
  trust line ("X of Y sentences checked, N pages read"); `sites` / `exclude_sites` limit or skip
  domains; `follow_up_of` answers a follow-up from the saved quotes without searching again; the
  report page reads like the chat (serif), shows a skeleton while loading and a real "not found",
  and exports off the main thread.
- Measured on the bench: see research-evals.md, "SOTA program".
