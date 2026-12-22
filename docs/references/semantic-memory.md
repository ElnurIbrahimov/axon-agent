# Semantic memory recall

Memory entries are embedded as they are written (when an embedding model is configured in
Settings, "Auto" uses the first available one) and recalled by a blend of recency and
similarity instead of keywords alone. This describes the current (v36) behavior.

## Write path

- Embed on add/edit in the background; a failure never blocks the write (the entry stays
  recallable by recency and keywords). An edit clears the old vector in the same statement,
  so a failed re-embed leaves `embedding NULL` for the backfill to repair.
- The embed result is stored only when the row still carries the text that was sent: an
  edit that lands mid-flight wins, so a stale blob can never rank a row by its old text.

## Recall path (per turn)

- The query (the last TWO user messages, so follow-ups keep their anchor) is embedded once
  per turn (small LRU) and the scope is ranked by a fused score:
  a vector arm and a lexical arm (BM25 over each row's words, tags and linked-entity names;
  about 150 English function words never count as query words) reciprocally fused (RRF, k=60),
  blended with usage
  reinforcement and recency - `score = fused * (0.85 + 0.15 * usage) + recency * 0.15`.
  An absent arm contributes nothing (an un-embedded row can rank on lexical hits alone);
  rows with no arm signal fill the remaining slots on usage + recency.
  `usage` = ln(1 + serves) / ln(21), capped at 1 - rows that keep proving useful rank higher.
  Vector matches below the recall floor (0.33, moved per embedding model by the offset of its
  merge threshold) are not served.
- The query embedding gets 3 s (`RECALL_EMBED_BUDGET_MS`); past it (a slow provider, or one
  busy with a backfill) keyword recall serves the turn. Background embedding never holds a lock
  that recall waits on.
- Vectors from a different embedding model are treated as absent (a foreign vector space is
  ignored rather than mixed in).
- With no embedding path live, recall degrades to a lexical token ranking, then to pure
  recency - it never injects nothing when the store is non-empty.
- Pinned rows lead unconditionally and are ranked first into the prompt.
- The prompt builder holds back candidates whose tokens are ~85% contained in an
  already-selected row, so the budget reaches distinct facts instead of near-duplicates.

## Prompt caps (per turn)

- `MEMORY_PROMPT_MAX_ENTRIES` = 50 entries and `MEMORY_PROMPT_MAX_CHARS` = 8k chars of
  non-pinned content; pinned rows draw from their own `MEMORY_PINNED_MAX_CHARS` = 4k budget
  so a large pinned store cannot starve every non-pinned row. Oversized rows are skipped,
  never section-killers.
- Only `{id, content}` are serialized into the prompt; usage is stamped (`last_used_at`,
  `used_count`) for exactly the rows the capped prompt carried.

## Maintenance (memory screen)

- **Rebuild embeddings** re-embeds rows whose vector is missing or stale, in bounded
  batches; run it after restoring a backup or changing the embedding model. A batch the
  provider refuses is split until the refused memory stands alone; one it refuses on its own
  (while taking the others) is marked `embed_failed:<model>` and skipped until it is edited or
  the model changes.
- **Nothing is merged or deleted on a schedule** (2026-11-16). The daily upkeep only
  *counts* likely duplicates (cosine >= the model's merge threshold AND the same subject) and
  the weekly memory check-up shows each as a card: *Merge* (the newer row is kept, the other's
  tags join it, the other goes to Recently deleted) or *Keep both*. The automatic merge it
  replaced had kept the longer text and deleted the other, which once deleted the owner's
  "lives in Lisbon" because "sister lives in Lisbon" looked like a richer version of it.
- **Same subject** means a strict extension that names no other person, or a high token
  overlap. Extra words like sister, colleague, сестра or bacısı make it a different subject
  (`MEMORY_OTHER_PERSON_WORDS`); that rule also guards the write-time paraphrase merge, which
  now stores a new row when unsure instead of overwriting or dropping one.
- **Merge duplicates** (memory screen) is the owner's explicit one-tap version: it merges every
  group at once, keeps the newest row of each, asks for confirmation first, and everything it
  removes lands in Recently deleted.
- **Recently deleted** (memory screen, bin icon): every delete path (the owner, the memory
  tool, a merge, a resolved conflict, wiping a pool) writes the row to `memory_trash` (v60) in
  the same transaction, with its pool, tags, pin and entity links. *Restore* brings it back
  with its revision trail; the bin empties itself after 30 days.
- **Deleting takes the copies too** (`MemoryRepository.deleteMemory`; not a merge or a conflict).
  At once and with no model call: the "About the user" profile loses the sentences that said it
  (`forgetInProfile`; words a memory that is left still uses do not count), and the nightly
  summaries of the names it was linked to are erased, to be written again without it. The next
  daily profile build is told what was deleted, also below five memories. A cloud chat whose stored
  context blocks were built before the profile lost something drops them once
  (`SentContext.builtAtMs`, `AgentMemory.profileForgotAt`). The model that reads a
  compaction summary is told what he deleted, and the same fact is not saved again; a change to it
  ("cancelled the plan") is, and so are his own words in a new message. *Undo* gives the profile
  its text back. A build never clears a profile he wrote himself.
- An extraction "update" may only target rows offered to it in the same turn, and never one
  longer than an update may write (400 characters): such a row is offered cut and marked
  read-only, because an update replaces the whole record.
- The daily upkeep (the duplicate count, the conflict scan, the weekly check-up, emptying the
  bin) and VACUUM run in a WorkManager job only while the phone is charging and idle; app start
  only checkpoints the WAL and prunes old revisions.
- Deleting an assistant hides it for 10 s with an Undo; its chats and memories are deleted when
  that window ends (the memories land in Recently deleted).

## Privacy

- Embeddings are computed by your configured provider. With no embedding model configured,
  nothing leaves the device and recall falls back to the previous behavior.

The storage format is a float32 blob per entry plus the model id that produced it, so
switching embedding models simply re-embeds (old vectors are ignored rather than mixed).


## Truth maintenance (v40)

- Every content-replacing operation (edit / extraction update / merge / conflict resolution /
  restore) appends the REPLACED text to `memory_revision` with `valid_from`/`valid_to` in the
  same transaction; a delete preserves the final text before the row disappears. The memory
  detail sheet renders the timeline with per-version restore (restore itself is append-only).
- Recall teaches recent transitions: entries superseded within 90 days ride the prompt as
  `"previous"` (max 10 entries, 120 chars each) so the model knows what changed, not just
  the current value.
- The extractor may declare `"reason":"conflict"` when a fact is no longer true; on demand,
  "Check for conflicts" pairs same-subject rows (cosine from 0.75 up + shared tokens) for
  keep-newer / keep-older - both keep the losing text in the survivor's trail. There is no
  keep-both button: dismissing the sheet simply leaves both rows untouched.

## Lifecycle (v40) and entities (v41)

- A review queue flags rows older than 180 days that were never served, are not pinned, and
  were not acknowledged in 90 days: Keep (snooze), Edit, or Forget. Nothing is deleted
  automatically; Forget sends the row to Recently deleted.
- Ranking reinforcement: `usage = ln(1 + serves) / ln(21)` scales the fused score by up to
  +15% (`fused * (0.85 + 0.15 * usage)`), and recency adds a separate `recency * 0.15` term.
- Extraction ops may carry up to 3 `entities` (people/places/projects) and 3 `tags`; the
  detail sheet shows both, the memory page filters by tag chips, and the lexical ranking arm
  matches tags. Entity rows link through `memory_entity_link` (idempotent unique pair).

## Capture beyond the turn (v40)

- Compaction distillation: when auto-compaction creates a summary, an aux job distills
  durable facts from it (same ops contract + gates as post-turn extraction).
- "Learn from tool results" (default OFF) folds bounded calendar/contacts/calls/SMS results
  from the last exchange into extraction input.
- Outside text: post-turn extraction (memories and commitments) reads only the owner's own words
  in his message, never a screen block or a forward. While the chat holds outside text he has not
  cleared with "I trust this chat" (`ShellRisk.untrustedSourceInChat`: a page, an SMS, a forward,
  his screen, a photo, a sub-agent's report), the input is his line alone: no replies, no context
  line, and nothing on a bare go-ahead; the "Learn from tool results" block still rides along when
  on. Such a chat's compaction summary is not distilled.

## Changes that keep notes current (W4, 2026-11-20)

- **Slots and stale facts (M2).** The extractor names a fact's slot (`slot:owner.home_city`). A new
  value for the same slot adds a row and tags the older one `suspect:stale`; nothing is replaced or
  deleted on its own. A nightly `staleness` step labels today's rows against related current-state
  rows (KEEP / STALE / UNKNOWN). Recall serves a stale row with "may be outdated - see #id", the
  profile skips it, and the weekly check-up asks "Still true?".
- **Events (M3).** Relative times are written as absolute dates and tagged `event:YYYY-MM-DD`;
  recall says past / today / upcoming. An older event without a day carries the day it was noted.
- **Same-name people (M4).** A conflicting role raises "Same Kamran?" in the check-up; only an
  owner-confirmed split makes a second entity (`kamran#2`). Second-hop recall and insights skip
  ambiguous names. Person pages show insight, dated facts, chats and upcoming dates, with merge
  and split.
- **Accepted advice (M6).** Advice the owner clearly accepted is kept, tagged `source:assistant`
  and labelled as such in recall.
- **A grounded day (M5).** `DayContext` gathers calendar, due commitments, due journal calls,
  yesterday's open loops, room disputes and failed jobs, with no model call, for the morning
  brief, the room standup and Today. The `commitments` tool lists, adds and closes them.
- **Receipts (M7).** "Noted: ..." with Undo and Edit under the reply; "How did it go?" once a dated
  event passes; Yesterday on Today; a "Schedule it" chip when a reply promises a reminder that
  was not scheduled; Markdown export and paste import.
- Measured: memory-evals.md.
