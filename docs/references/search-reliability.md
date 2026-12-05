# Search reliability (free-search round)

How the app's "Local Search" providers behave under rate limits, blocks, and outages.
Everything here is process-lifetime infrastructure: no disk, no cross-restart state.

## Result cache

Repeated queries within **10 minutes** are served from an in-memory LRU (32 entries)
without touching the engine. Rules:

- Only non-empty successes are cached; genuine empties are cheap to re-run and failures
  or anti-bot blocks must never serve.
- The cache key is the configured-instance id + result size + the params with top-level
  keys sorted, so key order from the model never fragments entries.
- `retrievedAt` is stamped at FETCH time, so a cached serve reports the true data age
  (up to 10 minutes old).
- Editing a provider keeps its id, so entries keyed on the old options can serve until
  they expire - TTL-bounded, accepted.

## Fallback chain

`search_web` runs the selected provider first, then the OTHER configured providers in
your list order (drag to reorder in Search settings). The next provider is engaged only
for retryable failures:

- retryable: provider-specific auth/quota (401/402/403), missing endpoints (404),
  transient conditions (408/409/423/425/429), provider outages (5xx), per-candidate
  timeouts (`SearchTimedOutException`), malformed bodies (`SearchRetryableException`
  from the shared decode helpers below), and network/DNS errors (`IOException`). Each
  provider has its own credentials and edge, so a failure here says nothing about the
  next candidate. (deep-20 C24 aligned this list with `isRetryableSearchStatus`.)
- NOT retryable: client-side bad requests (400/422) - the same request fails the same
  way everywhere, so the chain stops instead of shopping for a provider that accepts
  the same broken input.

Every engine body decode goes through ONE of the three shared helpers
(`decodeOrRetryable`, `parseToJsonElementOrRetryable`, `decodeFromJsonElementOrRetryable`
in `SearchFailures.kt`) so a drifting provider degrades to a retryable failure instead
of killing every candidate behind it; `SearchDecodeRetryableTest` scans the engines to
ratchet this (a raw `decodeFromString`/`parseToJsonElement`/`decodeFromJsonElement`
anywhere re-introduces the fatal-stop bug).

A genuine empty answer stops the chain too (it is an answer, not a failure). When every
provider fails, one error lists each attempt with a short reason. The result JSON gains
`via` (the provider that answered, always) and `fallback_from` (failed attempts, only
when a fallback happened). The settings list shows a **Primary** badge on the selected
provider; reordering keeps the selection attached to the same engine.

Scraping (`scrape_web`) deliberately has NO chain: it is a direct fetch of one URL, and
every engine's failure mode there is the same.

## Honest block detection (keyless engines)

- **Built-in (DuckDuckGo)**: classifies each response into results / genuine empty
  (the no-results markup) / blocked (202/403/429, challenge markers, or any unrecognised
  zero-result shape), with a per-engine circuit breaker that cools down after repeated
  failures.
- **Bing**: same treatment. Results are `li.b_algo` containers; a genuine empty is the
  `li.b_no` container ("There are no results for ..."); 403/429/503/5xx or any
  unrecognised zero-result shape is Blocked - never a lying "no results". (The phrase
  "There are no results" also appears inside Bing's embedded JS on RESULT pages, so
  emptiness is detected by DOM container, never by string search.) Result links wrapped
  in `bing.com/ck/a` click-trackers are decoded back to their real destination via the
  `u=` base64url parameter, so citations never point at tracking URLs.
- **Yahoo** (added 2026-11-02, keyless): the mobile results page, Bing's index behind
  Yahoo's own anti-bot layer, so it often answers while Bing blocks. Results are
  `section.algo-sr` blocks; the destination is decoded from the `/RU=` redirect; a page
  without result blocks is Blocked, never "no results". Same circuit breaker and egress guard
  as Bing. New installs get it in the free stack; older installs had it appended once to the
  end of their list (`yahoo_search_introduced`), so removing it later sticks.
- **SearXNG**: HTTP 429/403/503/5xx are classified as retryable refusals; 400/422
  stop; the remaining statuses fall through per the chain rules above.

## Recency filters

The keyless engines expose an optional `recency` parameter on `search_web`:

- **Built-in**: day/week/month/year -> `df=d|w|m|y` (verified live 2026-09-30).
- **Bing**: day/week/month -> `filters=ex1:"ez1|ez2|ez3"` (verified live: result count
  collapses from 125,000 for a month to 2,230 for a day). **Year is not honored by the
  endpoint** and is deliberately ignored rather than approximated.

Any absent or unrecognised value keeps the request URL byte-identical to the legacy
form, so nothing changes for existing behavior.

## Where things live

- `search/src/main/java/me/rerere/search/SearchResultCache.kt` - the cache.
- `search/.../SearchChain.kt` - `runSearchChain` + candidate plumbing + retryable rules.
- `search/.../SearchFailures.kt` - `SearchRetryableException` base.
- `search/.../DuckDuckGoSearchService.kt` / `BingSearchService.kt` / `YahooSearchService.kt` /
  `SearXNGService.kt` - classification, breakers, URL builders.
- `search/.../vertical/VerticalSearch.kt` - the free specialist indexes research uses.
- `app/.../data/ai/tools/SearchTools.kt` - the `search_web`/`scrape_web` tools.
