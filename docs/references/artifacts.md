# Artifacts

HTML/SVG documents produced in chat are first-class, saveable mini-apps.

## Lifecycle

1. A tool result carries an HTML/SVG document - either a JS skill's result (`run_js`,
   e.g. `virtual-piano`, `mood-tracker`) or an `eval_javascript` string that is a document.
2. The chat tool step detects it and offers the artifact preview sheet: **Open rendered
   preview** (sandboxed WebView), **Copy code**, **Share** (HTML/SVG file via the system
   share sheet), and **Save to gallery**.
3. Alternatively, any finished ```` ```html ````/```` ```svg ```` block in a message is a
   first-class artifact too: the code-block action row has the inline render toggle, the
   fullscreen open, download, copy - and a **bookmark icon that saves the document straight
   into the gallery** (it latches to a filled bookmark when the document is already saved,
   from either path - both store the raw document, so the content-hash dedupe converges).
4. Saved artifacts live in the `artifacts` table (AppDatabase v39) with a content-hash.
   Content lives in the DB, so the normal database backup carries artifacts with no extra
   work.
5. The gallery (drawer -> **Artifacts**, `Screen.Artifacts`) lists chain heads, pinned
   first, with a **search field**. Tap opens the document **full-screen** - the app WebView
   has JavaScript and localStorage enabled, so a saved document is a working, offline
   micro-app. Row actions: pin, share, rename, delete, and **Version history** when the
   document has more than one revision.

## Revisions

Iterating on an artifact (the model's own chips - "Fix cutoff", "Add reset" - produce an
edited document) chains revisions instead of piling up duplicate gallery rows:

- `save()` resolves the latest revision of the same **title + source** chain and inserts
  the new content as its next revision (`parent_id`, `version`); re-saving identical
  content bumps the existing row instead.
- The gallery shows only **heads** (the newest revision of each chain); a `vN` suffix
  appears on the card once a document has more than one revision.
- **Version history** (row menu) lists every revision with size and date; each row can be
  **opened** full-screen or **restored** (restore re-saves that older content as a new
  head, so history is append-only and never lost).

## Storage isolation

Web storage is partitioned by origin, and RikkaHub renders every document through a
virtual host (`rikkahub.local`). To keep micro-apps from sharing one localStorage bucket
(they used to - two apps could collide on the same keys), each document now loads under
its own subdomain origin:

- saved artifacts: `https://a<artifact-id>.rikkahub.local` - **stable across version
  updates**, so an app's saved state survives edits;
- unsaved previews (code blocks, tool previews): `https://a<content-hash>.rikkahub.local` -
  isolated per document.

One-time note: localStorage written before this change (under the bare `rikkahub.local`
origin) is orphaned; nothing shipped relied on it.

## Content policy

Every document, saved or previewed, gets the app's Content-Security-Policy added to its
`<head>`. A document cannot opt out: a policy it ships itself is applied as well, and the
browser enforces both, so it can only narrow the app's policy. The policy:

- loads scripts, styles and fonts only inline or from the app itself (`https://rikkahub.local`,
  which serves the libraries bundled in `assets/html/`: markdown-it, KaTeX, highlight.js,
  Mermaid); no CDN;
- allows images from `data:`, `blob:` and the app's own hosts, media from `data:` and `blob:`;
- blocks every network request (`connect-src 'none'`), form posts and `<base>`.

Inline ```` ```html ```` / ```` ```svg ```` previews get the same policy and their own origin
(`a<content-hash>`), like unsaved previews above.

The policy cannot stop a script from navigating the whole page away (`location = ...`).

## Notes for prompts and skills

- `eval_javascript` runs in QuickJS (no DOM). It can *build* an HTML string; the rendering
  happens in the app WebView once the result is saved or previewed.
- Skills that ship a UI return their document from `ai_edge_gallery_get_result` like any
  other result; the artifact path above applies unchanged.
- Saving is always explicit (the Save button / the bookmark icon). Nothing lands in the
  gallery automatically.

## Schema / backup

- `artifacts` table: id, title (`<title>`-derived, renameable), kind (html|svg), content,
  content_hash (indexed; dedupe is hash-based in the save planner), source (`run_js:<skill>` | `eval_javascript` | `chat`),
  conversation_id, pinned, parent_id, version, created_at, updated_at.
- AppDatabase v39 (`AutoMigration(38, 39)`, additive columns + one index); the reconciler
  creates the table (+ indices) for restored upstream backups that predate it and backfills
  the revision columns on v38-era files.

## Ultra round - perf, search, compare, storage (v2.8.60)

- **Light gallery**: `ArtifactDAO.listHeadsSummaries()` feeds the gallery without the
  content column (`length(content)` computed in SQL); the full document loads only when a
  card is opened or shared.
- **Off-main opens**: every open path builds the wrapped html, hashes it and writes the
  content cache on `Dispatchers.IO`; `WebViewPage` reads the cached file via `produceState`
  with a centered loader. A 512KB main-thread write/read used to sit in the tap handler and
  in composition.
- **Search**: artifacts are a first-class arm of the unified search (chip + section,
  escaped LIKE over title/kind/source; tap opens the viewer).
- **Oversized docs (>512KB)**: the gallery tap offers Share (open externally) instead of a
  dead-end snackbar; the preview sheet keeps its existing Share.
- **Version compare**: the history dialog gains "Compare with current" - a word-level diff
  (same tint as the chat regenerate diff) capped at 32K chars per side, with a size note
  beyond that.
- **Storage**: the gallery footer shows count + total size and offers "Delete unpinned..."
  (whole chains, one undo). Fixed semantics: single delete now removes the entire revision
  chain - previously "Delete permanently" left the previous revision resurrecting as a new
  head.
