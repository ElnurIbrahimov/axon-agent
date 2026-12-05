# Search everything

The search page is a single surface over every searchable store in the app. Chips
pick the arms; ALL queries them in parallel and answers within one debounce window
(300 ms, conflated — a fast typist never queues stale queries).

## The arms

| Kind | Source | Match | Tap → |
|---|---|---|---|
| Messages | message FTS index | full-text, relevance/newest/oldest sort | opens the chat at the node |
| Memories | the assistant's memory pool (semantic → lexical fallback) | meaning + words | opens the memory page |
| Chats | conversation titles | substring | opens the chat |
| Skills | installed skill name/description | substring | opens Skills |
| Jobs | scheduled jobs (name/prompt/description/tags) | substring | opens the job detail |
| Runs | agent-run ledger (kind/domain/error/metadata) | substring | opens the Agent activity board |
| Files | agent workspace + upload/images/videos folders | substring, or glob with `*`/`?` | opens the file externally; long-press copies the path |

Every DAO-backed arm escapes user text before it reaches SQL (`escapeLikeWildcards`)
and declares `ESCAPE '\'` on each LIKE arm, so a typed `%` searches for a literal `%`
instead of matching everything. The files arm never leaves the device — it is a bounded
walk (hidden entries skipped, 5 000-entry visit cap, 50-hit limit) over the app's own
sandbox folders, and opening a file goes through the app's FileProvider.

## What is deliberately not here

- **Documents (attachment text).** Attachments are chunked into the document store with
  an FTS index, but the search page's arms are name/title surfaces; a full-text document
  arm needs its own result shape (chunk snippets + jump-to-document), so it is deferred
  rather than half-shipped.
- **External storage.** The files arm searches the app sandbox only — media on
  `/sdcard` would need `READ_MEDIA_*` grants and a much larger walk.
- **Content search by the model.** The `file_search`-style tool arm for the assistant is
  separate; this page is the human surface.

## Files & tests

- `app/src/main/java/me/rerere/rikkahub/ui/pages/search/SearchVM.kt` — all arms + kinds.
- `app/src/main/java/me/rerere/rikkahub/ui/pages/search/SearchPage.kt` — chips, sections,
  rows, navigation.
- `app/src/main/java/me/rerere/rikkahub/data/files/FileSearchService.kt` + 
  `ui/utils/OpenFileExternally.kt` — the files arm.
- `ScheduledJobDao.search` / `AgentRunDao.search` + repository `search()` — the jobs and
  runs arms.
- Tests: `ScheduledJobSearchQueryTest`, `SearchJobsWiringTest`, `SearchRunsWiringTest`,
  `FileSearchServiceTest`, `SearchFilesWiringTest`, `AgentRunRepositoryTest` (wildcard
  escaping behavior).
