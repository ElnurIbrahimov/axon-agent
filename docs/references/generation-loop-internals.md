# Generation-loop internals: fallbacks, parallel tools, cache hygiene, re-entries

Reliability rules inside the agent loop.

## Cross-provider fallback

Each assistant can list **fallback models** (assistant settings). When a generation fails
with a retryable error - 429/5xx/404/408-425, a context-limit overflow (including the HTTP 400
OpenAI, Anthropic and Gemini answer it with), a rejected credential (401/402/403: the
provider's key is parked and a fallback with its own key may answer), a blocked prompt or
output, or a connection failure - the loop rebuilds the request against the next enabled
model in the list (primary first, deduplicated, capped at 4) and tells you in the turn:
*"Switched to X (reason)"*. Any other 400 and user cancellation never trigger a switch: a
malformed request fails the same way everywhere, and an aborted turn stays aborted.

## Parallel tool batches

Tools that declare themselves `parallelSafe` (pure, idempotent reads like `search_web` and
`scrape_web`) run concurrently within one model step instead of one after another; results
are re-keyed and re-ordered by tool-call id, so the transcript looks identical. A mixed batch
is split into runs in call order: each run of *consecutive* parallel-safe tools runs at once,
every other tool runs alone, one after another (`parallelSafe` is only a hint: the tool policy
must also call the tool read-only, so approval-gated tools such as web fetch/extract and any
mutating tool keep the sequential path with its approval flow). Each finished result is
applied and shown as it completes. A single tool failure yields that tool's error result;
cancellation still tears the whole batch down.

## Cache-friendly placeholders

Prompt-cache hits require a stable request prefix, but some placeholders (`{cur_date}`,
`{battery_level}`) change between requests and used to churn the system prompt. With
"Cache-friendly placeholders" on (default), volatile values are deferred: the stable part
of the system prompt stays byte-identical, and the volatile lines ride the per-turn tail
block instead. Turn the toggle off to restore in-place substitution. The stats page shows
an estimated "Cache saved" figure when the provider reports cache-read usage and prices for
both cache reads and writes are known.

## Writing into a reply again (re-entries)

A turn writes into a reply it already wrote in five places: the approval resume, the reflection
retry, the context-limit retry, a failover and the resume after a dropped connection.
`TurnRunner.reenterReply` (service/chat/turn) runs all of them the way Continue runs:

- the reply's usage and step list are set aside and added back after the run, however it ends
  (Stop and failure included), so the run's own totals add to them instead of replacing them;
- a stop the app forced on the reply is cleared first, so a retry that finishes does not read
  "Stopped early";
- the attempt owns the reply, so a Stop marks it cancelled and a failure marks it failed, and a
  dropped connection after it is picked up again.

A failed request leaves the turn's usage so far on the reply, so a retry adds to it.

An approval resume deliberately starts with a fresh step budget (`maxSteps`), a fresh loop-guard
trip count and a fresh turn clock: he is present and just answered, so the rest of the task gets
a full turn. The other re-entries spend from the first attempt's clock and keep its counters
(`TurnAttempt.forRetries`).

A call with side effects runs only after its "started" mark is saved (`awaitToolStartSaved`):
killed mid-call, the replay then reads "may have happened", not "never ran". Reads skip the
wait. A turn's failure reaches the caller behind every chunk emitted before it, so retry decisions
see the step that just ran.
