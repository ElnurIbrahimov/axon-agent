# Tool surface: naming, families, and budget

**Audit reference:** 2026-10-18 P2.1.7. This is the human-facing contract for the model's
tool registry. The machine-enforced parts live in `ToolSurfaceBudget.kt` and
`ToolPolicyMetadataTest`; a tool that is not classified there fails the `:app` unit tests, which
`tools/verify.sh` runs (and CI's `verify-fast.yml` on every push; see [gates.md](gates.md) for
whether that lane is green yet).

## Naming scheme

- `snake_case`, `verb_noun` (or `verb_noun_qualifier`): `read_file`, `browser_click_and_read`,
  `create_calendar_event`.
- Every name matches `^[a-z][a-z0-9_]{2,40}$` — no spaces, no CamelCase, no dots.
- Destructive/egress intent stays visible in the verb: `delete_*`, `send_*`, `write_*`,
  `upload_*` are expected to need approval; `read_*`/`list_*`/`search_*`/`get_*` should be
  read-only.
- A tool must declare its `ToolPolicyClass` in `ToolPolicyMetadata` in the same change that
  registers it (default-deny otherwise).

## Overlapping families (disambiguation rules)

When two tools can plausibly serve the same request, the descriptions must say which one to
use and why. Current families and their rule of thumb:

| Family | Members | Rule |
|---|---|---|
| Shell | `workspace_shell`, `workspace_run_background`, `termux_*`, `shizuku_exec`, `ssh_exec`, `ssh_exec_saved` | `workspace_*` for the in-app proot workspace; `termux_*` for the Termux app; `shizuku_exec` for Shizuku-backed ADB; `ssh_exec*` for a remote host. Descriptions cross-reference the siblings. Every command asks unless YOLO is on; then only YOLO's tripwire asks, after outside text, for the high-risk commands listed in [security-hardening.md](security-hardening.md) section 1 (`YoloTripwire`, `ShellRisk`). With YOLO off, a workspace whose shell is set to run unasked still asks for a command the review flags or one proposed after outside text. There is no read-only auto-approve. "Allow for this task" lasts until the turn ends with nothing waiting for him (in long-task mode, until the task ends) or 15 minutes pass unused. A workspace may show his Download folder at `/download` (off by default, per workspace): a fresh read-only copy per command, and reading it is a personal read (C3). The workspace page's "Set up Python" (his tap only) installs Ubuntu's python3-pandas, python3-openpyxl and python3-matplotlib as a background command he can cancel. |
| Termux files | `termux_read_file`, `termux_write_file`, `termux_edit_file` | Files in Termux without the shell: read by line range past the output cap (no approval inside the Termux home, asks anywhere else such as shared storage or `~/storage`; never unattended), write atomically or append, edit by exact replacement (both ask, per chat only, never unattended). Content travels base64 as arguments, never as shell text; key and credential paths are refused. |
| Skills <-> Termux | `skill_import_from_termux`, `skill_export_to_termux` | Import installs a skill from a Termux folder with every file beside SKILL.md (references, scripts), so `use_skill(path=...)` can read them; export mirrors an installed skill into `~/.rikkahub/skills/<name>/` so its scripts run in Termux. Both ask (import never permanently, export per chat at most) and never run unattended. |
| Web | `search_web`, `web_fetch`, `web_extract`, `scrape_web`, `browser_*` | `search_web` finds sources; `web_fetch`/`web_extract`/`scrape_web` read a known URL; `browser_*` drives a real WebView (JS, login state, multi-step interaction). `web_fetch` fills `{{key:NAME}}` from Settings › Keys at run time (URL path/query or header values only, https only (plain http only to a listed My servers host), only for the key's hosts, every redirect hop checked); the value is masked back to the placeholder in the result and the request log, and the stored call keeps the placeholder. `web_fetch` takes `method` GET, HEAD, POST, PUT, PATCH or DELETE; the last four write, run only in the app or his own private Telegram chat with the bot, and ask for approval each time unless YOLO is on (a chat grant covers only GET and HEAD; under YOLO a write asks once after outside text). In those runs it (and the Telegram browser) may reach the hosts listed in Settings › Network › My servers; a raw JSON answer comes back up to 32 KB. A YouTube video link read by `web_extract` (article/text) or a plain `web_fetch` GET (article/text, no headers, no `{{key:…}}`) comes back as its captions (`YoutubeCaptions`): the watch page's caption list, the best track (his phone's language, then English, written before auto-generated), a transcript with a timestamp every 30 s in the usual `start_index` windows; "This video has no captions" when none is listed, `captions_unreadable` when YouTube lists a track but sends no text back (a spike: YouTube's page is not a stable API). |
| Email | `email_list_unread`, `email_search`, `email_read` | His one IMAP account from Settings › Connections › Email (app password sealed with the Keystore, never an argument or a result); they exist once an account is saved. Read-only: the folder is opened with EXAMINE, bodies are fetched with BODY.PEEK, so nothing is marked read, moved or deleted; only UID SEARCH and UID FETCH are sent, 20 s timeouts. `email_list_unread` (folder, limit ≤ 25, since_days ≤ 30) and `email_search` (from, subject, text, since, limit ≤ 25) list newest first with an `id` like `INBOX:7:4821` (folder, UIDVALIDITY, uid: after the server renumbers the folder an old id answers `stale_id`, never another message); `email_read` (id, max_chars 8K default, 32K at most) returns the text part (HTML turned into text with Jsoup, links as "label (domain)" with the domain in ASCII, so a lookalike shows its `xn--` form, table cells kept apart, images never loaded) and attachments by name, type and size only. Class REMOTE_READ in the "personal data reads" family: asks in a chat ("Allow in this chat" at most), never unattended except through a job's Email read pin (which seals the run); its results are outside text (provenance `email`) and count as a personal read. Sending mail still opens his mail app (`send_email_intent`). |
| Documents | `make_document`, `make_slides`, `make_spreadsheet` (and `write_text_file`, `render_chart`) | Real files made offline by the document engine (an offscreen WebView with no network: CSP `connect-src 'none'`, no inline script, a 403 interceptor, the sink guard): `make_document` = PDF or Word (.docx) from Markdown (tables, math, ```mermaid, ```chart), `make_slides` = PowerPoint (.pptx, 3 themes, editable charts, notes), `make_spreadsheet` = Excel (.xlsx, formats, formulas, frozen header). The model gives content only: Kotlin picks `Documents/Axon/<sanitized name>.<extension by format>`, never overwrites (" (2)"), writes through MediaStore; pictures only from this chat's files, Documents/Axon or Pictures/Axon. WRITE_LOCAL family "document makers": no approval, and only in a turn he is present for (his in-app chat or his own private Telegram chat, `isInteractiveCaller`; otherwise `not_present`), never unattended, 30 files a day. Result `{path, uri, mime, bytes}`; the reply shows the file as a chip (Open, Share, Save), as it does for `write_text_file`/`zip_files` saved in Documents/Axon; in his own Telegram chat the bot sends a made file back as a document. `share` takes `path` for a file in Documents/Axon, the chat files or a workspace's `files/` (FileProvider, `EXTRA_STREAM`, real MIME type; anything else is `path_not_shareable`). `write_text_file` is for plain text formats (.md, .csv, .html, .txt). `render_chart` draws line, bar, stacked_bar, pie and scatter charts in the chat (READ_ONLY); its `save_png` also saves the chart, drawn by the engine, as a PNG in Pictures/Axon (a bare name) or Documents/Axon, only in a turn he is present for (his in-app chat or his own private Telegram chat, `isInteractiveCaller`; otherwise `save_error: not_present` and the chart still shows), never over a file, within the same 30 a day. |
| Alarms | `set_alarm`, `set_timer` (and `schedule_job`, `commitments`) | A real alarm (`set_alarm` hour 0-23, minute 0-59, optional label and weekly `days` mon…sun) or countdown timer (`set_timer` seconds 1-86400, optional label) in his clock app, through `AlarmClock.ACTION_SET_ALARM` / `ACTION_SET_TIMER` with `EXTRA_SKIP_UI` (no clock screen; the `SET_ALARM` permission). They ring even with Axon closed. WRITE_LOCAL family "alarm clock": no approval, and only in a turn he is present for (his in-app chat or his own private Telegram chat, `isInteractiveCaller`; otherwise `not_present` before any intent fires), never unattended. Android drops a clock screen opened from the background, so with no Axon screen visible and no exemption (its Accessibility service, draw over apps) both answer `alarm_needs_app_open` before firing. `set_alarm` then reads the phone's next alarm back (`AlarmManager.getNextAlarmClock`, up to 2 s): `verified` and "Alarm set for …" only when it is that very time (the same minute); an earlier standing alarm is `dispatched` and "Asked the clock app. Your next alarm is at HH:MM, so I can't confirm this one yet."; anything else is `dispatched` and "Asked the clock app …; not confirmed". A timer can't be read back, so it is always `dispatched` and "asked". No clock app is `no_clock_app`. A failed or denied call doesn't count as a kept reminder promise (`ReminderPromise`). A reminder with text at a date stays `schedule_job`; a to-do with a due time rings by itself (`commitments`). |
| Calendar | `calendar_query`, `calendar_add_event`, `calendar_update_event`, `calendar_delete_event`, `create_calendar_event` | `calendar_query` reads his events (ids included). The three edits write through `CalendarContract` with no Calendar screen (the Calendar local tool, `READ_CALENDAR` + `WRITE_CALENDAR`): `calendar_add_event` (title, start, end defaults to an hour later or the next day for `all_day`, location, description, `calendar` by name or id, else the one of his own primary calendars he named last time (a shared or secondary calendar named for one event never becomes the default), else his only primary calendar; with two or more of his own and none named it answers `pick_calendar` with their names; an all-day event runs UTC midnight to midnight), `calendar_update_event` (by `event_id`, optional `calendar`: title, start, end, all_day, location, description; moving start alone keeps the length), `calendar_delete_event` (by `event_id`, optional `calendar`). Each reads the row back for its effect (`verified` when the title and start match, the deleted row gone). A repeating event's time and its deletion are left to his Calendar app (`recurring_event`); a read-only calendar is `read_only_calendar`; an event with guests other than him, or one someone else organizes (IS_ORGANIZER 0, or an ORGANIZER that is neither his account nor the calendar's owner), is `event_has_guests`; an event on someone else's calendar he can edit (OWNER_ACCOUNT ≠ ACCOUNT_NAME, unless he owns it on his account at owner access, like a Google calendar he made; a synced calendar with no OWNER_ACCOUNT counts as someone else's, a phone-only one as his) is `not_his_calendar` unless the call names that calendar. The card names the event: "Delete “Dentist” Sat 5 Dec 10:00 from Personal", "Change … : new start …", "Add … to Personal". What asks: add and update ask each call unless he chose "Allow in this chat" or "Always"; the delete asks every call (no chat grant, `NO_CHAT_GRANT`; no Always, NO_ALWAYS_ALLOW). With YOLO on, in his own chat all three run with no card unless outside text came in this turn (a `calendar_query` counts), when YOLO's tripwire asks once (add and update since wave 1: an event a page asked for lands in his calendar and its invites). None runs unattended; all three are PRESENCE_ONLY, so in a turn he is not present for they are refused with `not_present` before any card, YOLO or not (and the tools refuse it themselves). `create_calendar_event` stays the intent fallback that opens his Calendar app pre-filled. |
| Files | `read_file`, `list_files`, `find_files`, `workspace_read_file`, `workspace_*`, `file_info` | Workspace-prefixed tools stay inside the user's workspace sandbox; bare file tools operate on user-visible storage (all-files access). `read_file` returns a PDF, DOCX, PPTX, XLSX or EPUB as text through the attachment parsers (200K characters at most); an old .doc/.xls/.ppt gets a save-as message. |
| Cron/automation | `schedule_job`, `edit_job`, `trigger_job_now`, `get_job_history`, `workflow_*` | `schedule_job` = recurring/one-shot LLM job; `workflow_*` = a fixed multi-step automation graph; `trigger_*` never edits the schedule. `schedule_job` takes `ask_policy` [ask\|deny] and `deliver_to` [app\|telegram] (a job asked for from his Telegram chat answers there by default; the app sends the answer, the job never calls `telegram_send_message`); `edit_job` takes both plus `actions`. A job runs unattended; what it may do beyond that is only what he pinned on its page (an exact `web_fetch` GET or `termux_run_command` he approved once, or a personal-data read). A run with any pin is sealed: no search, no other fetch, no send, and a refused call fails instead of parking. A rename, a description or tag change (other than the `brief` tag) or a pause keeps the pins; any other edit cancels them. No tool can create a pin. Tasker's `RUN_JOB` (always with the token, refused while automations are paused) fires a job by id with its pins. See `security-hardening.md`, "Pinned approvals". |
| Memory | `memory_tool`, `memory_*` helpers, `commitments` | One memory family; new helpers must extend `memory_tool` rather than add a sibling name. `memory_tool` asks every call, except a `create` when the owner's own latest message asks to remember (remember / yadda saxla / unutma / запомни) and no outside text entered the turn (`ownerAskedToRemember`). A `create` carries `source` (`said` only when he clearly said it; anything else counts as `inferred`) and `hedge` (his own unsure words, verbatim); `memory_search` hits add `how`, `confidence` and `quiet` only when a record is not a plain sure fact he said (see [memory-model.md](memory-model.md)). `commitments` is the open-loop ledger the Today page shows (list never asks; add and close ask). Its `add` takes an optional `cue_type` (person / app / place / wifi_charging / calendar / topic) and `cue` text (max 60 chars, none for wifi_charging); the cue is attached armed with origin `tool`, a bad one is refused before anything is written, and `list` shows each loop's `cue_type`, `cue` and `cue_state`. |
| Crew | `room_task`, `room_board`, `room_claims`, `room_pass` | `room_task` adds, claims, assigns, completes, blocks and drops board work; `room_board` reads it (and the claims list). `room_claims` states a claim with its source, backs or disputes a colleague's (a dispute needs a reason), records a decision, or withdraws one's own; room-only, never unattended, no approval card in an interactive room. A board item goes to a helper through `subagent_dispatch`'s `task_id` (B7; `room_delegate` is gone). In a one-to-one chat `room_task` and `room_board` exist only while its crew task runs, and a lead with seats keeps them out of `tool_search`. `room_pass` (optional `react`: one emoji) is how a member stays quiet instead of writing: offered on every turn of a room with two or more members (never deferred behind `tool_search`), READ_ONLY, no card, also in someone else's turn; the generation loop ends the turn once it ran, and the room shows no bubble, only the pass, or the emoji as a reaction on the message the turn answers. A turn that also ran another tool still posts. The `PASS` and `REACT` words keep working for models without tool calls. |

New tools must add a row or extend an existing one here before they are merged.

## Budget

`ToolSurfaceBudget.MAX_REGISTERED_TOOLS = 245` (240 until 2026-11-20, when `commitments` made it 241;
2026-12-03 added the three read-only email tools `email_list_unread`, `email_search`, `email_read`,
then the three document makers `make_document`, `make_slides`, `make_spreadsheet`, then `set_alarm`,
`set_timer`, `calendar_add_event`, `calendar_update_event`, `calendar_delete_event`; 2026-12-07 added
`room_pass` (253); 2026-12-08 removed the seven companion-keyboard tools `keyboard_type`,
`keyboard_read_field`, `keyboard_delete`, `keyboard_clear`, `keyboard_editor_info`,
`keyboard_set_cursor`, `keyboard_select_range`, leaving `keyboard_press_key` as Enter only (246);
2026-12-15 removed `room_delegate`, whose job is `subagent_dispatch`'s `task_id` now (245)).
`ToolPolicyMetadataTest` fails the build when the scraped registry exceeds the ceiling, a
name violates the pattern, or the registry stops matching the policy table. Raising the
budget is deliberately a code change with a reviewer-visible diff — not a side effect of
adding one more tool.

## Policy classification

See `ToolPolicyMetadata` (source of truth) and `ToolPolicyMetadataTest`:
- `READ_ONLY`/`REMOTE_READ` are the only auto-approved classes.
- Anything that writes, sends, spends, or is privileged must require approval and is denied
  unattended unless explicitly reviewed (`UNATTENDED_ALLOWED_KEEPS`).
- No permanent "Always" grant (`ToolApprovalDefaults.allowsAlwaysAllow` is false) for:
  - `NO_ALWAYS_ALLOW`: tools whose argument is the blast radius (file overwrite, move and
    delete, zip and unzip, JS, MCP install, saved SSH hosts);
  - the chat-scoped set: shells, device control, personal-data reads, browser actions;
  - argument-scoped reads;
  - every relayed `mcp__` tool.

  "Allow in this chat" and YOLO still approve them.
- Tools of one family (`TOOL_FAMILIES`) carry the same grant rules; `ToolFamilyConsistencyTest`
  enforces it.

## Someone else's chat: the safe list (2026-12-03)

When someone other than the owner talks to Axon (another person's Telegram chat, a group, a room bridged
to one: `isOthersTurn`), only these tools exist (`OTHERS_SAFE_TOOLS`, default deny). Every other
tool, any tool added later included, is not offered there and fails `not_present` if called.
`security-hardening.md`, "Other people", has the rules.

| On the safe list | Limit there |
|---|---|
| `search_web` | — |
| `web_fetch`, `web_extract` | GET or HEAD only, public hosts only, no `{{key:…}}`; `web_extract` never renders (`render` refused) |
| `get_weather` | — |
| `render_chart` | shown only, never saved (`save_png` refused) |
| `get_time_info`, `update_plan` | — |
| `room_pass` | a member of a room bridged to one staying quiet or reacting with an emoji |
| `tool_search` | finds only the tools above |

A new tool joins this list only with a reviewed entry in `OthersSafeListPolicyTest`. The provider's
own built-in tools follow the same rule there: image generation is dropped, search and URL context
stay (`modelForRun`).

## Parameter changes (SOTA program, 2026-11-19)

New abilities ride existing tools as parameters (the registry sits at its 240-tool budget).

- `take_screenshot.save_to_gallery` (boolean, default false): the capture stays in the app's
  cache (JPEG) unless the owner asked to keep it; before this every agent screenshot was also
  written to Pictures/Axon/Screenshots and so into the phone's photo backup (F9).

- `deep_research.sites` / `deep_research.exclude_sites` (arrays of domains, at most 5 / 10): a run
  limited to some sites adds `site:` terms to every search, drops results and in-page links from other
  sites and skips the specialist sources; left-out sites join the owner's blocked list for that run (R9).
- `deep_research.follow_up_of` (a run_id): answers a follow-up from that run's saved quotes with
  the writer and the sentence check, no new search; an unknown run or one with no saved
  sources returns `unknown_run` (R9).
- `browser_snapshot.include_text` (boolean, default false): the snapshot always lists the page's
  headings and frames between the numbered controls; with `include_text` it adds up to 80 short
  lines of the page's own text (R9).
- `tap.nx` / `tap.ny` and `long_press.nx` / `long_press.ny` (numbers, 0-999): a position on a grid across
  the whole screen instead of pixels, so a spot read off a downscaled screenshot lands right (P2).
- `expect` (object: `package`, `text_present`, `screen_changed`) is declared on `tap`, `long_press`,
  `click_node`, `set_text` and `swipe`; `text_present` is now checked against every visible window's
  text, and the result says `expect_verdict` (P2).
- `take_screenshot` returns `screen_size`, `image_size` (as sent to the model), `scale` and a `tap_hint`;
  `read_window_tree` adds `checked` / `selected` / `focused` / `password` / `hint` / `range` per node and
  lists the other visible windows' nodes tagged with their `package`, which `click_node` and `set_text`
  act on (the screen guard judges that node's own window) (P2).
- `keyboard_press_key.key` (string, optional): Enter only (`enter`, `return`, `search`, `go`, `send`,
  `done`, `66`; none means Enter), the focused field's own action key pressed through accessibility
  with any keyboard (Android 11+); any other key is `unsupported_key`. It registers with Screen
  automation, asks every call (chat grant at most), never runs unattended, and asks again for an
  Enter in a message field (`SensitiveTargetProbe`). The companion-keyboard tools and switch are gone.
- `find_node.match`, `click_node.match`, `set_text.match` (exact | contains | ignore_case) and
  `click_node.locator` (object: text, description, view_id, class, nx, ny, row): a recorded workflow's
  click carries its locator; when by/value finds nothing the best-fitting element is clicked (never a
  send/pay/delete/accept/grant one), and a replay that still finds nothing asks the model once to
  pick the same element on screen; the step is reported as repaired (P3).
- `read_window_tree.format` (lines | json, default lines): one line per element, `node_id Class
  "text" ~"description" [flags] (bounds)`, about a quarter of the JSON's tokens; every screen action
  adds `changes` (elements added, with node_ids, and removed); `find_node.wait_ms` (max 10000) waits
  for a match; `scroll.until_text` / `scroll.max_scrolls` scroll until the text is on screen (P4).

## Parameter changes (Team, batch 4, 2026-11-24)

Sub-agent teams ride `subagent_dispatch`; no tool was added (the cap stays at 241).

- `subagent_dispatch.tasks` (array of `{agent, task, label}`, 1-6, with an `items` schema): one call
  starts a team. One approval card lists every member and brief; the team id is the call's id; members
  past the assistant's cap wait QUEUED (in order) instead of being rejected; a model on the phone or
  the home network runs one member at a time. Foreground returns ONE joined result
  `{team, status: done|partial|failed|running, members: [{id, agent, label, status, result, error, steps,
  tools_used, searches, sources_read, tokens, seconds, child_conversation_id}], note}`, each result cut
  to `min(6 KB, 28 KB / N)` with the in-band marker; a member that cites sources it never opened adds
  `no_sources_read: true`. Background posts ONE parent message with N results (an atomic latch picks
  the last member to finish), and the N parts split one tool-output budget. `task` still starts one.
- `subagent_dispatch.wait` (all | any, default all): `any` returns the first member that finishes well
  and stops the rest.
- `subagent_dispatch.agent` (and `tasks[].agent`) is an enum of the calling assistant's own roster
  (`Assistant.subAgents`), then the shared library (`Settings.subAgents`), in roster order; a roster
  entry shadows a shared one of the same name, a disabled agent is absent, two with one name fail
  loudly. The agent's persona and lessons are the child's system prompt; its model, tools (a ceiling
  for a request's `tools`), memory (none by default) and limits (a ceiling; its per-run token cap
  force-stops the child like the hard cap) are fixed at dispatch. A run without an agent takes the assistant's
  `subAgentModelId` / `subAgentSystemPrompt`. `system_prompt` is now extra instructions for one run;
  in a team, `model_id` and `tools` apply to members without an agent.
- An assistant with an enabled roster of its own sees `subagent_dispatch` without `tool_search` (it
  joins that assistant's core set at the call site, not `CORE_TOOL_NAMES`), and gets the tool even with
  the Sub-agents switch off. The description lists the roster (name, what it is good at, and "only when
  the owner names it" for agents he keeps to himself) and nothing live.
- `@Name` of his own roster agent in his own latest message is his consent to that dispatch
  (`ToolApprovalDefaults.OWNER_REQUEST_CONSENT`); see security-hardening.md.
- `subagent_list` adds `team`; `subagent_get` adds `team`, `agent_id` and `child_conversation_id`.
- His own channels (the Telegram bot's chats) are offered `subagent_dispatch` and `subagent_list` /
  `subagent_get` / `subagent_cancel` too, though they count as headless; a dispatch from there runs in
  the foreground (`run_in_background` is forced false) so its result comes back in the same reply. Cron,
  workflows, sub-agents and automations are still refused `no_recursion` (2026-11-30, E6).
- An agent set to "only when the owner names it" (`autoDelegate = false`) is refused `owner_names_only`
  ("<name> works only when the owner names it") unless his own last message names it, with or without
  `@`; a helper's result or an app-written message after his message does not count (2026-11-30, E14c).

## Parameter changes (Crew, B7, 2026-12-15)

Rooms and Teams became one system, the crew; one tool left (`room_delegate`, cap 245) and none was added.

- `subagent_dispatch.task_id` (string, one helper only, never with `tasks`): in a crew chat with a
  board (work mode, or while its crew task runs) it hands that board item to the helper. The item
  is claimed for the run before the run starts (work that is free, or the caller's own claim with
  no run yet), with a lease that outlasts the longest run; the helper always works in the
  background; a run that cannot start gives the claim back; the run's result settles the item
  (done with its text, or blocked with why) when the crew chat next reconciles its workers.
  Elsewhere it fails `not_a_crew_chat`; an item not on the board `unknown_task`; one somebody else
  holds `not_claimable`. The answer adds `task_id` and `claimed: true`; the effect is
  `dispatched`. It adds no grant: the dispatch keeps its class and floors (PRIVILEGED, asks,
  chat-scope only, never unattended).
- `subagent_dispatch.agent` lists the calling assistant's seats only: the shared library became
  seats on every lead with Sub-agents on (B7a). "Only when the owner names it" is read by
  `CrewSeats.onlyWhenNamedRefusal`; a crew task he started ("Crew task: …") is his consent.
- A crew task's read item for one of the lead's seats runs as that crew member's helper (a
  foreground team of the step's helpers, in chats of their own); everything else is an attended
  turn with approvals. `room_task action=plan` makes an item without `kind: "read"` an act item.
- In a one-to-one chat with a lead (B7 §2.3) `room_task` and `room_board` exist while its crew task
  runs; every visible turn is the lead's.
- A helper's Termux (RT-T, the owner's decision): `termux_run_command` in shell-line mode only, and
  only for a command the dispatching chat's own grants cover ("Allow for this task" on the tool,
  "Allow <host> for this task"; a stored Always grant never covers a shell), decided by the main
  chat's own rules with YOLO left out. Anything else answers "Not run: this command would need your
  approval, and helpers can't ask. Ask the lead to run it in the chat." with no card; a start-up or
  client-config write is refused by the unattended block before it could park. No grant there, no
  tool; no shell beside a web grant (a shell reads his files); no other Termux tool for a helper.

## Overwrites keep the old file (2026-11-28)

No new tools; two tools gain an `overwrite` parameter and every file write that can replace
something states it.

- `zip_files.overwrite` and `ssh_download.overwrite` (boolean, default false): an existing
  destination / local file is refused (`file_exists`) unless it is true. Before this both
  replaced it silently.
- Every overwrite keeps the old file in the 7-day agent trash first (`files/agent-trash`):
  `write_text_file`, `write_binary_file`, `copy_file`, `move_file`, `batch_copy`,
  `batch_move`, `unzip_file`, `zip_files` and `ssh_download`, on local paths and on
  content:// documents (read through the resolver, then truncated). When that copy fails, the
  file is not replaced (`trash_failed`). The single-file tools return `replaced_to_trash`.
- A content:// document that already holds data now needs `overwrite=true` on
  `write_text_file`, `write_binary_file`, `zip_files` and a `copy_file` / `move_file`
  destination. These used to truncate it even with overwrite off, and a granted tree can be his
  safe-backup folder. A document counts as empty only when its stream reads nothing or, when it
  cannot be opened, the provider itself answers missing or 0 bytes (`ContentUriResolver.providerSaysEmpty`);
  an offline cloud document (FileNotFoundException) holds data. An unzip into a granted tree never
  replaces a folder entry (`entry_is_directory`), and zip_files / ssh_download / a content:// copy
  refuse a local folder destination (`is_directory`).
- content:// writes open with mode "wt" ("w" only where "wt" is unsupported): plain "w" does not
  truncate on many providers, and a shorter write left the old tail behind.
- The refusal reads: use a new name; only replace it if the owner asked.
- An address of the app's own (`content://<app>.fileprovider/...`) passes the same path rules as the
  file's normal path (2026-12-22): skills, staged Forge skills, a workspace's `AGENTS.md` and Linux
  root are `path_protected` for every writing tool, and `content://<app>.documents/...` is read-only.

## Every other tool, one line each (2026-12-16)

AGENTS.md rule 5 asks for a line here for every tool. The tools the sections above do not name are
listed below with their `ToolPolicyClass` (`ToolPolicyMetadata` is the source of truth for the class
and the approval rules). `ToolPolicyMetadataTest` fails when a classified tool has no line anywhere
in this file, so a new tool adds its line here (or to a family row above) in the same change.

| Tool | Class | What it does |
|---|---|---|
| `ask_user` | READ_ONLY | Ask the user one or more questions when you need clarification, additional information, or confirmation. |
| `batch_delete` | WRITE_LOCAL | Delete many files or directories in one call. |
| `browser_back` | REMOTE_READ | Navigate the browser one step back in history. |
| `browser_click` | PRIVILEGED | Click an element matching a CSS selector. This, `browser_click_and_read`, `browser_submit` and Enter by `browser_press_key` always ask when they would press Send, Pay, Delete or the like (security-hardening.md, "Screen presses after outside text"). `python tools/browser-press-probe/run.py` checks what it reads off sample pages. |
| `browser_current_url` | REMOTE_READ | Return the browser's current URL and page title. |
| `browser_done` | READ_ONLY | Signal that the AI has finished its current browser task. |
| `browser_eval_js` | PRIVILEGED | Run arbitrary JavaScript in the page and return its last expression. |
| `browser_forward` | REMOTE_READ | Navigate the browser one step forward in history. |
| `browser_get_dom` | REMOTE_READ | Extract a simplified outerHTML of a CSS selector (default 'body'). |
| `browser_get_links` | REMOTE_READ | List up to 100 anchor links inside a CSS selector (default 'body') as {links:[{href, text}], count}. |
| `browser_get_text` | REMOTE_READ | Returns the main article content via Readability.js by default, falling back to selector-based extraction if Readability fails. |
| `browser_open` | PRIVILEGED | Navigate the in-app browser to a URL. |
| `browser_press_key` | PRIVILEGED | Synthesize keydown + keyup events on the active element. |
| `browser_screenshot` | REMOTE_READ | Capture the visible viewport of the browser as a PNG vision attachment. |
| `browser_scroll` | PRIVILEGED | Scroll the page in a direction (up/down/top/bottom). |
| `browser_select` | PRIVILEGED | Pick the value of a dropdown (an HTML select element). |
| `browser_snapshot` | REMOTE_READ | List the page's visible buttons, links, fields and other controls as numbered lines; click, type or select by number. |
| `browser_submit` | PRIVILEGED | Submit a form. |
| `browser_type` | PRIVILEGED | Type text into an input/textarea/contenteditable matching a CSS selector. |
| `browser_wait_for` | REMOTE_READ | Pause until a CSS selector reaches a target state. |
| `check_app_updates` | REMOTE_READ | Check GitHub Releases for a newer version; on this fork's own builds it reports `local_build` and makes no request. |
| `check_token_usage` | READ_ONLY | Read the running input + output token totals for a conversation and compare them against the assistant's soft / hard token-budget caps. |
| `clipboard_tool` | WRITE_LOCAL | Read or write plain text from the device clipboard. |
| `conversation_search` | READ_ONLY | Full-text search across the user's past conversations to recall specific information they mentioned before. |
| `create_contact` | WRITE_LOCAL | Open the system Contacts app pre-filled with a new contact the user can review and save. |
| `create_directory` | WRITE_LOCAL | Create a directory (and any intermediate directories, like mkdir -p). |
| `deep_research` | SPEND | Run deep multi-source research on ONE question and return a cited report. |
| `delete_file` | WRITE_LOCAL | Delete a file or directory. |
| `delete_job` | WRITE_LOCAL | Permanently delete a scheduled job and its run history. |
| `delete_ssh_host` | WRITE_LOCAL | Delete a saved SSH host by name. |
| `dismiss_notification` | WRITE_LOCAL | Dismiss an active notification by its key (obtained from list_active_notifications or list_recent_notifications). |
| `download_file` | REMOTE_READ | Download a file into the public Downloads folder. |
| `edit_image` | SPEND | Edit one or more existing images with a text instruction (restyle, combine, remove/add elements). |
| `eval_javascript` | PRIVILEGED | Execute JavaScript code using QuickJS engine (ES2020). |
| `exec_job_read` | READ_ONLY | Read the output of a job started on any execution surface, by line range. |
| `exec_job_stop` | WRITE_LOCAL | Stop work this agent started: kills a Termux session, terminates a background command's process, or stops a workspace background process. |
| `exec_jobs_list` | READ_ONLY | List work started from THIS conversation on any execution surface (Termux commands and sessions) with its status, exit code and log size. |
| `external_automation_add_trusted_package` | WRITE_LOCAL | Add a caller package name to the trusted list. |
| `external_automation_remove_trusted_package` | WRITE_LOCAL | Remove a caller package from the trusted list. |
| `external_automation_set_enabled` | WRITE_LOCAL | Enable or disable the External Automation Intent API. |
| `external_automation_status` | READ_ONLY | Status of the External Automation feature: the master toggle, the trusted caller packages, whether a caller token is set. |
| `find_node` | READ_ONLY | Find accessibility nodes in the active window matching a selector. |
| `generate_bug_report` | WRITE_LOCAL | Build a bug-report ZIP: the last ~5000 lines of secret-redacted logcat, app/device/Android versions and a README of what is left out. |
| `generate_image` | SPEND | Generate one or more images from a text prompt using the user's configured image model. |
| `generate_music` | SPEND | Compose a piece of music or a song from a text prompt with the user's music service. |
| `generate_video` | SPEND | Generate a video from a text prompt using the user's configured video provider. |
| `get_audio_info` | READ_ONLY | Get the device's current audio state, including ringer mode, whether music is currently playing, and whether wired/Bluetooth headphones are connected. |
| `get_battery_status` | READ_ONLY | Get the current battery status of the device, including charge percentage, charging state, plug type, health, temperature, voltage, and battery technology. |
| `get_brightness` | READ_ONLY | Get the device's current screen brightness (0-255) and whether automatic brightness mode is enabled. |
| `get_location` | READ_ONLY | Get the device's current location (latitude, longitude, accuracy). |
| `get_media_status` | READ_ONLY | Get the current media playback status: whether something is playing, the source, position, duration, and metadata. |
| `get_storage_info` | READ_ONLY | Get total, free, and used storage space on the device's internal and external storage. |
| `get_telephony_info` | READ_ONLY | Get telephony / SIM information including carrier, network operator, network type, phone type, and whether a SIM is present. |
| `get_volume` | READ_ONLY | Get the current volume of an audio stream (media, ring, notification, alarm, voice_call, system). |
| `get_wifi_info` | READ_ONLY | Get the device's current Wi-Fi connection info including SSID, BSSID, IP address, link speed, and signal strength (RSSI). |
| `global_action` | PRIVILEGED | Perform an Android system action: back / home / recents / notifications / quick_settings / lock_screen / power_dialog. |
| `grant_directory_access` | PRIVILEGED | Open the system directory picker so the user can grant persistent read+write access to a storage tree (USB / SD / Downloads / Pictures / Drive / Dropbox / OneDrive). |
| `keystore_decrypt` | PRIVILEGED | Decrypt base64 ciphertext with an AES-256-GCM keystore key and its IV. |
| `keystore_delete_key` | PRIVILEGED | Delete a key from the Android Keystore by alias. |
| `keystore_encrypt` | PRIVILEGED | Encrypt base64 plaintext with an AES-256-GCM keystore key. |
| `keystore_generate_key` | PRIVILEGED | Generate a hardware-backed key in the Android Keystore. |
| `keystore_list_keys` | READ_ONLY | List all keys in the Android Keystore. |
| `keystore_sign` | PRIVILEGED | Sign base64-encoded data with an RSA keystore key (SHA256withRSA). |
| `keystore_verify` | READ_ONLY | Verify a base64 signature over base64 data against an RSA keystore key. |
| `launch_activity` | WRITE_LOCAL | Open one specific screen (activity) of an installed app. |
| `launch_app` | WRITE_LOCAL | Open an installed app by its package name. |
| `list_active_notifications` | READ_ONLY | Notifications currently in the status bar / shade (vs list_recent_notifications = the 3-day history). |
| `list_app_activities` | READ_ONLY | List the activities (screens) declared by one installed app, as {name, exported, label}. |
| `list_call_log` | READ_ONLY | List recent phone calls from the device's call log. |
| `list_contacts` | READ_ONLY | List the device's contacts. |
| `list_granted_directories` | READ_ONLY | List directory trees the user has granted persistent access to via grant_directory_access (USB / SD / Downloads / cloud). |
| `list_installed_apps` | READ_ONLY | List installed apps as {label, package, version, has_launcher}. |
| `list_jobs` | READ_ONLY | List scheduled jobs. |
| `list_recent_notifications` | READ_ONLY | Return notifications captured by the in-app listener over the last 3 days (kept on the phone, so they survive a restart), ordered oldest -> newest. |
| `list_sensors` | READ_ONLY | List all available sensors on the device, including their type, vendor, and operating range. |
| `list_sms_inbox` | READ_ONLY | List SMS messages from the device's inbox. |
| `list_ssh_hosts` | READ_ONLY | List all saved SSH hosts (name, host, port, user, has_password, has_private_key). |
| `list_storage_volumes` | READ_ONLY | List physical storage volumes (internal, SD card, USB) via StorageManager. |
| `list_zip_contents` | READ_ONLY | List the entries of a .zip archive without extracting. |
| `mcp_add` | WRITE_LOCAL | Add a new MCP server. |
| `mcp_delete` | WRITE_LOCAL | Remove an MCP server. |
| `mcp_get` | READ_ONLY | Return the full configuration of a single MCP server by id, including its redacted headers and the list of tools it currently exposes. |
| `mcp_list` | READ_ONLY | List all configured MCP servers with their connection status and tool counts. |
| `mcp_list_tools` | READ_ONLY | List the MCP tools exposed by one server (when id is provided), or aggregated across all enabled servers (when id is null/absent). |
| `mcp_set_enabled` | WRITE_LOCAL | Toggle a server's enabled flag. |
| `mcp_set_tool_approval` | WRITE_LOCAL | Set the needsApproval flag on a single MCP tool exposed by a given server. |
| `mcp_test` | REMOTE_READ | Force a re-connect + tool re-sync for a server right now and report the result. |
| `mcp_update` | WRITE_LOCAL | Replace an existing MCP server's configuration in one shot. |
| `nfc_read_tag` | READ_ONLY | Read NDEF records from an NFC tag. |
| `nfc_write_tag` | WRITE_LOCAL | Write NDEF records to an NFC tag. |
| `notification_action_click` | WRITE_LOCAL | Fire one of a notification's action buttons. |
| `notification_reply` | WRITE_LOCAL | Reply to a notification in one call. |
| `notification_status` | READ_ONLY | Snapshot of the notification listener: whether the OS has bound it, buffer and whitelist sizes, whether forwarding is on. |
| `open_file` | WRITE_LOCAL | Open a file in the user's OS viewer (Gallery / PDF reader / audio player / text editor). |
| `open_url` | WRITE_LOCAL | Open a URL in the system's default handler app (browser for http/https, dialer for tel:, maps for geo:, mailto: for email, etc.). |
| `open_wifi_settings` | WRITE_LOCAL | Open the system WiFi Settings page so the user can connect to a network, forget one, or toggle WiFi. |
| `pause_job` | WRITE_LOCAL | Pause a job — keeps the row but stops future fires until resume_job. |
| `pause_media` | WRITE_LOCAL | Pause audio currently playing via play_media. |
| `play_media` | WRITE_LOCAL | Start a new playback session from position 0 with system media controls (lock-screen notification, Bluetooth buttons). |
| `post_notification` | WRITE_LOCAL | Post an Android notification on behalf of the user. |
| `read_sensor` | READ_ONLY | Read a single value (or short averaged sample) from a named device sensor, e.g., accelerometer, gyroscope, light, proximity. |
| `recent_chats` | READ_ONLY | List the user's recent conversations with you to understand their preferences and ongoing topics. |
| `record_audio` | PRIVILEGED | Record audio from the microphone for a bounded duration (up to 30 minutes). |
| `research_digest` | SPEND | Run a SNIPPET-ONLY research digest on ONE topic: searches the web but never fetches pages, then synthesizes a short cited digest from the snippets. |
| `research_history` | READ_ONLY | List recent saved deep-research runs (question, status, age, conversation id). |
| `resume_job` | WRITE_LOCAL | Resume a paused job — re-enables future fires. |
| `resume_media` | WRITE_LOCAL | Resume playback. |
| `run_js` | PRIVILEGED | Run a JavaScript skill installed in the user's skills directory. |
| `save_ssh_host` | WRITE_LOCAL | Save an SSH host's address (host, port, user) under a short name so ssh_exec_saved / ssh_upload / ssh_download can reach it by name. |
| `scan_media` | WRITE_LOCAL | Notify Android's media scanner about file paths so they appear in gallery / music apps. |
| `scroll` | PRIVILEGED | Scroll the active window (up/down/left/right). |
| `search_contacts` | READ_ONLY | Search the device's contacts by name or phone substring. |
| `search_sms` | READ_ONLY | Search SMS inbox messages by body substring (case-insensitive LIKE). |
| `seek_media` | WRITE_LOCAL | Jump to a specific position (milliseconds from start) in the active media session. |
| `send_sms` | WRITE_REMOTE | Send an SMS text message to a single recipient programmatically. |
| `send_sms_intent` | WRITE_REMOTE | Open the system SMS composer pre-filled with recipient and message body. |
| `set_brightness` | WRITE_LOCAL | Set the device's screen brightness (1-255). |
| `set_dnd` | WRITE_LOCAL | Set Do Not Disturb: all (DND off), priority (priority interruptions only), alarms (alarms only) or none (total silence). |
| `set_ringer_mode` | WRITE_LOCAL | Switch the phone's ringer between normal, vibrate and silent. |
| `set_torch` | WRITE_LOCAL | Turn the camera flashlight (torch) on or off. |
| `set_volume` | WRITE_LOCAL | Set the volume of an audio stream (0-100 percent). |
| `set_wallpaper` | WRITE_LOCAL | Set the device wallpaper from a local image file (file:// URI). |
| `show_image` | WRITE_LOCAL | Display an image file inline in the chat (Telegram: sends as a real photo). |
| `show_location_on_map` | WRITE_LOCAL | Open the user's default maps app showing the given place / address / coordinates. |
| `show_toast` | WRITE_LOCAL | Show a brief toast popup over whatever is currently on screen. |
| `skill_get_content` | READ_ONLY | Show a skill's full markdown content, description, and current enabled state without running it. |
| `skill_install_from_text` | PRIVILEGED | Install a skill from raw text (markdown or JSON) the model already has. |
| `skill_install_from_url` | PRIVILEGED | Download and install a skill from a URL. |
| `speech_to_text` | SPEND | Listen to the microphone and convert spoken words to text. |
| `ssh_forget_host_key` | WRITE_LOCAL | Remove the stored host key for an SSH host from known_hosts. |
| `ssh_upload` | WRITE_REMOTE | Upload a local file from the device to a remote path on a saved SSH host using SFTP. |
| `stop_media` | WRITE_LOCAL | Stop the active media session and dismiss the notification. |
| `take_photo` | PRIVILEGED | Open the system camera so the user can take a photo. |
| `telegram_add_whitelist` | WRITE_REMOTE | Add a Telegram user id (or chat id) to the bot's whitelist of allowed senders. |
| `telegram_delete_commands` | WRITE_REMOTE | Reset the bot's /commands menu to ONLY the built-in commands (/start, /help, /new, /stop, /status, /model, /ratelimit). |
| `telegram_disable` | WRITE_REMOTE | Stop the Telegram bot service and clear the enabled flag. |
| `telegram_enable` | WRITE_REMOTE | Enable the Telegram bot — starts a foreground service that long-polls for incoming messages. |
| `telegram_get_commands` | READ_ONLY | Get the current /commands menu the bot exposes to Telegram users. |
| `telegram_remove_whitelist` | WRITE_REMOTE | Remove a Telegram user id (or chat id) from the bot's whitelist. |
| `telegram_send_document` | WRITE_REMOTE | Send a local file through the bot as a document (50 MB cap); chat_id defaults to the default chat. |
| `telegram_send_photo` | WRITE_REMOTE | Send a local photo through the bot (10 MB cap; larger goes as a document); chat_id defaults to the default chat. |
| `telegram_set_assistant` | WRITE_REMOTE | Bind a specific assistant (by UUID) to handle inbound Telegram messages. |
| `telegram_set_commands` | WRITE_REMOTE | Add custom commands to the Telegram /commands autocomplete menu. |
| `telegram_set_default_chat` | WRITE_REMOTE | Set the default chat id for outbound messages. |
| `telegram_set_token` | WRITE_REMOTE | Save the Telegram bot token from BotFather. |
| `telegram_status` | READ_ONLY | Get current Telegram bot configuration AND whether the long-poll service is actually running. |
| `termux_session_kill` | PRIVILEGED | End a Termux session opened by termux_session_start. |
| `termux_session_list` | READ_ONLY | List this chat's live Termux sessions (id, created, last activity). |
| `termux_session_read` | READ_ONLY | Re-read a session without sending input. |
| `termux_session_send` | PRIVILEGED | Type input into a session and read what comes back. |
| `termux_session_start` | PRIVILEGED | Open a persistent, interactive Termux terminal session (tmux-backed, real pty). |
| `text_to_speech` | SPEND | Speak text aloud to the user using the device's text-to-speech engine. |
| `transcribe_audio_file` | SPEND | Transcribe speech in an audio file via whisper.cpp on Termux. |
| `use_skill` | READ_ONLY | Load and apply a skill to get specialized instructions or capabilities. |
| `verify_fingerprint` | PRIVILEGED | Show the system biometric prompt to verify the user's identity using fingerprint, face, or other registered biometric. |
| `vibrate` | WRITE_LOCAL | Vibrate the device for a short duration, or follow a custom on/off pattern. |
| `video_generation_status` | READ_ONLY | Check video generation tasks: status (pending, running, succeeded, failed) and the result when done; `check_again` asks the provider once more about a task the app gave up (free, makes no new video). |
| `wake_screen` | WRITE_LOCAL | Turn the screen on. |
| `whisper_status` | READ_ONLY | Check whether whisper.cpp transcription is ready to use. |
| `workflow_create` | WRITE_LOCAL | Create a workflow: a trigger plus a fixed graph of steps; the approval card shows the whole graph. |
| `workflow_delete` | WRITE_LOCAL | Delete a workflow and all of its run history. |
| `workflow_dry_run` | REMOTE_READ | Test a saved workflow without side effects: reads run for real, everything else is stubbed. |
| `workflow_get` | READ_ONLY | Fetch the full definition of one workflow plus its last 10 runs. |
| `workflow_list` | READ_ONLY | List all workflows. |
| `workflow_run` | WRITE_LOCAL | Fire a workflow synchronously regardless of its trigger. |
| `workflow_set_enabled` | WRITE_LOCAL | Enable or disable a workflow. |
| `workflow_update` | WRITE_LOCAL | Replace an existing workflow's full definition. |
| `workspace_background_kill` | WRITE_LOCAL | Stop a background process started with workspace_run_background. |
| `workspace_background_status` | READ_ONLY | Check the status and captured output of background processes started with workspace_run_background. |
| `workspace_create_folder` | WRITE_LOCAL | Create a directory (and any missing parent directories) using the assistant's bound workspace Rootfs. |
| `workspace_edit_file` | WRITE_LOCAL | Edit a UTF-8 text file using the assistant's bound workspace Rootfs. |
| `workspace_read_folder` | READ_ONLY | Recursively list a directory using the assistant's bound workspace Rootfs, as an indented tree. |
| `workspace_write_file` | WRITE_LOCAL | Write a UTF-8 text file using the assistant's bound workspace Rootfs. |
