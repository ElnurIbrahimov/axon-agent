# Search date filters - what actually exists

**Audit reference:** 2026-10-18 P1.4.6, corrected 2026-10-23 (audit item 4.7).

This document used to claim the keyless backends "cannot honour" a date filter. That is false for
two of them and was contradicted by the code, so it is corrected here rather than left standing.

## What the providers actually do

| Provider | Date capability | Where |
|---|---|---|
| Bing (keyless SERP) | **Yes** - the age filter `filters=ex1:"ez1\|ez2\|ez3"` (day/week/month). | `search/…/BingSearchService.kt` `buildBingUrl` |
| DuckDuckGo (html + lite endpoints) | **Yes** - the `df` parameter (d/w/m/y), verified live 2026-09-30. | `search/…/DuckDuckGoSearchService.kt` `buildDdgUrlFor` |
| Brave/Tavily/Exa-style keyed APIs | Varies per provider and per key tier. | not used by the keyless chain |

## How the filter is chosen

The engine infers a recency window from the ROOT question only (`inferRecency`, word-bounded so
"newspaper" does not read as "news"), giving `day` / `week` / `month` / `year` or nothing. Evergreen
questions get no filter, because filtering them would silently drop the best (older) sources.

## What the model is told

- The synthesis prompt states the active window explicitly and asks the report to disclose it
  (audit item 4.7). Before that, a report over a filtered corpus could read as complete coverage.
- Published dates are still not asserted unless a fetched page states one; a guessed date is worse
  than no date.

## Known limits (honest)

- The filter is provider-side and coarse: Bing and DDG are asked for a window, and neither
  guarantees that every result carries a trustworthy publication date.
- Providers in the chain that ignore the parameter are not marked as unfiltered in the coverage
  note, so a mixed chain can return older pages than the window implies.
- No test asserts that a provider honours the filter, because that needs a live endpoint.

## Revisit conditions

Implement richer date handling only if:

1. A provider exposes a documented `publishedDate` field (then populate `SearchResult.publishedDate`
   and honour per-provider filters, marking unfiltered providers in the coverage note).
2. The chain gains a keyed provider with a stable freshness API.
