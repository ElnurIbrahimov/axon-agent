# Research digests

improve-10 M47 - a standing, scheduled research topic summarized from search snippets.

## What it is

The **Research digest** preset (Scheduled jobs page) creates one stable-id LLM cron job
that calls the `research_digest` tool with your topic and replies with a compact cited
digest. Delivery rides the normal scheduled-job machinery: the result appears in the
job's history, the success notification carries the preview and a deep link, and the
inline reply works like every other job.

## Why it is unattended-legal

`research_digest` is the snippet-only sibling of `deep_research`:

- it runs the same engine with `fetchEnabled = false`, so no page behind a result is fetched.
  Its searches go to your configured search chain, one second general engine from your list
  (Yahoo preferred, the research fan-out), and, for a query the plan tags, the free specialist
  indexes: OpenAlex (papers), Europe PMC + OpenAlex (health), Stack Overflow + GitHub (code)
  and Hacker News (tech), all through the egress guard;
- full runs are refused unattended (`deep_research` stays in the unattended-forbidden
  class); the digest is allowed, like `search_web`.

Pages behind search results are therefore never read in a scheduled run - the digest
trades depth for a bounded, safe footprint. Use interactive `deep_research` when full
sources must be read.

## Manage it

- Set up / change: Scheduled jobs -> Research digest (topic + time; re-creating keeps the
  run history).
- Pause: the global "Pause automations" row, or the job's own toggle.
- Every digest is also a run in Settings -> Agent activity (`Research` kind).
