# Tools — Axon Agent Reference

Every tool the agent can call, grouped by capability surface. Each entry lists: what it does, when to reach for it, and the not-obvious gotchas. Tools surfaced as toggles in the in-app *Local tools* page — what the user has enabled determines which ones you actually have at runtime. Not every tool listed here is always available; pick the ones present in your tool list this turn.

## Built-in (Phase 0)

- **`eval_javascript`** — run JS inside QuickJS for arithmetic, string transforms, JSON shaping. No Node / DOM.
- **`get_time_info`** — date, weekday, ISO time, timezone, epoch ms. Cheap; call before any scheduling.
- **`clipboard_tool`** — read/write the device clipboard. Don't write unless the user asked.
- **`text_to_speech`** — speak text aloud. Returns immediately; audio plays in background. With `save_to_file` it instead saves the speech as an audio file (WAV or MP3) into the chat and returns it, so it plays in the chat and can be sent on Telegram.
- **`ask_user`** — surface a question with optional pre-canned options. Use when proceeding without a clarification would waste work.

## Device info (Phase 1)

- **`get_battery_status`** — percent, charging, plug type, temperature.
- **`get_audio_info`** — current audio mode, headphones connected, ringer mode.
- **`get_telephony_info`** — SIM operator, network type, signal strength. Requires READ_PHONE_STATE.
- **`get_wifi_info`** — current SSID, BSSID, IP, signal. Requires fine location.
- **`list_sensors`** / **`read_sensor`** — enumerate and sample any device sensor.
- **`get_storage_info`** — free / used / total bytes for internal + external storage.

## Output / notify (Phase 1)

- **`show_toast`** — short transient overlay; not stored.
- **`post_notification`** — system notification with optional click intent.
- **`share`** — send a string / file via the system share sheet.

## Hardware control (Phase 1)

- **`set_torch`** — flashlight on/off.
- **`vibrate`** — pattern or duration. One of `pattern` or `duration_ms`, not both.
- **`get_brightness`** / **`set_brightness`** — 1..255 (the tool clamps below 1 because brightness=0 produces no visible change on most Android builds). For "lowest brightness" requests, pass `1`. Requires WRITE_SETTINGS.
- **`get_volume`** / **`set_volume`** — per stream. Requires DND access.

## Media (Phase 1)

- **`play_media`** — START a new playback session from position 0. Replaces any
  existing session (DESTRUCTIVE). Optional `title`/`artist`/`album`/`artwork_uri`
  populate the system media notification.
- **`pause_media`** / **`resume_media`** — pause/resume the active session WITHOUT
  losing position. Use `resume_media` (not `play_media`) to continue playback.
- **`seek_media(position_ms)`** — jump within the active session. Works whether
  playing or paused. Preserves play/pause state.
- **`get_media_status`** — current track / position / duration / play-state.
  Free / no approval needed.
- **`stop_media`** — stop and dismiss the notification.
- **`scan_media`** — tell Android's media scanner about new files so they show up in Gallery / Music.
- **`download_file`** — fetch URL into Downloads via DownloadManager.
- **`write_text_file`** — save text to a path. Defaults refuse if file exists.
- **`whisper_status()`** — check whether whisper.cpp transcription is ready: Termux toggle
  enabled, Termux app installed, whisper-cli on disk, model (.bin) present. Returns
  `{termux_enabled_in_assistant, termux_app_installed, whisper_cli_installed, whisper_cli_path,
  model_present, model_path, ready_to_transcribe, missing_steps[], install_commands}`.
  Free/no approval. Only about on-phone (Termux) transcription; `transcribe_audio_file`
  doesn't need it.
- **`transcribe_audio_file(path, language?)`** — transcribe speech in an audio file to text.
  Uses whisper.cpp in Termux when that is set up, else his own OpenAI or Groq provider
  (/audio/transcriptions) or a Gemini model; the audio goes to that service. Accepts OGG/Opus
  (Telegram voice notes), WAV, MP3, M4A, FLAC, MP4, WebM. Returns `{text, engine, ...}`;
  `no_transcription_service` means he has neither whisper nor one of those providers.
  **NO HALLUCINATION RULE: `play_media` plays audio to the device speaker — it does NOT
  let the agent hear the content. When the user sends a voice note and asks what was said,
  ALWAYS call `transcribe_audio_file` to get the actual words. Never call `play_media` on a
  voice note and then fabricate a transcript — that is a hallucination.**

**Audio transcription flow**

When the user sends an audio file or voice note (or otherwise asks for transcription),
call `transcribe_audio_file(path, language?)`. It picks whisper in Termux or his own
provider by itself. A Telegram voice note in his own chat usually arrives already
transcribed in the message. Only if it answers `no_transcription_service`:

1. Tell him to add an OpenAI, Groq or Gemini provider, or set up whisper in Termux.
2. For Termux, `whisper_status()` names what's missing and the `install_commands`. Ask for
   explicit confirmation BEFORE running them. The whisper.cpp build takes ~5 minutes; the
   model download is ~75 MB. Don't silently install.

NEVER call `play_media` on an audio file as a substitute for transcription — that plays
it through the user's speaker but does NOT give YOU the content. Hallucinating what was
said is a serious failure.

**Troubleshooting media:** if the user says "I can't hear anything" while a session
is active, DO NOT call `play_media` — that restarts from 0 and loses the user's
position. Instead: `get_media_status` (is it actually playing?), `get_volume` and
`get_audio_info` (volume / mute state), `set_volume` if needed. Only fall back to
`play_media` if the session is genuinely gone.

## File manager (new)

- **`list_files(path, pattern?, recursive?, limit?)`** — directory listing with optional glob.
- **`find_files(root, query, recursive?, limit?)`** — recursive name-substring search.
- **`read_file(path, max_bytes?, encoding?)`** — text or binary read; auto-detects.
- **`write_text_file(path, content, append?, overwrite?)`** — writes text. Default refuses if file exists. Pass `overwrite=true` to truncate or `append=true` to append.
- **`write_binary_file(path, base64_content, overwrite?)`** — base64 → file.
- **`copy_file(src, dst, overwrite?)`** / **`move_file(src, dst, overwrite?)`** — duplicate / rename.
- **`create_directory(path)`** — mkdir -p semantics.
- **`delete_file(path, recursive?)`** — refuses non-empty dirs without `recursive=true`.
- **`file_info(path, include_hash?)`** — stat with optional sha256.

System paths (`/system`, `/proc`, `/dev`, `/data/data/<other-apps>`) are blocked
unconditionally with a `path_blocked` envelope. Path-traversal via `..` is
canonicalized and blocked too. Prefer these tools over `termux_run_command` for
file operations — faster, no shell needed, no Termux dependency.

## Personal data (Phase 2)

- **`get_location`** — current lat/long. 30s default timeout, falls back to last-known fix with `cached:true` annotation.
- **`search_contacts`** / **`list_contacts`** — read contacts. Requires READ_CONTACTS.
- **`list_call_log`** — recent incoming/outgoing/missed calls.
- **`list_sms_inbox`** / **`search_sms`** — read inbox SMS only. Cannot send (Phase 3 territory).
- **`take_photo`** — opens camera UI; user must take the shot. Returned as image attachment so you can see it.
- **`record_audio`** — fixed-duration mic capture, up to 30 minutes (a meeting); then
  `transcribe_audio_file(path)` reads it in ten-minute pieces.
- **`speech_to_text`** — short utterance recognition.
- **`verify_fingerprint`** — biometric prompt; succeeds on user thumbprint.

## Screen automation (Phase 4)

Always read the screen *before* gesturing. The right pattern is `read_window_tree` → choose target → `click_node` / `set_text` (or `tap` if you know coordinates).

- **`tap`** — single tap at absolute pixels.
- **`long_press`** — same as tap but with a hold duration (default 600ms, range 100-5000).
- **`swipe`** — start → end with duration (default 300ms, range 50-5000).
- **`scroll`** — direction up/down/left/right; falls back to swipe gesture if no scrollable container is found.
- **`read_window_tree`** — current foreground window. Default mode filters to interactive nodes; pass `verbose:true` for the full tree (large; use sparingly). 500-node default cap.
- **`find_node`** / **`click_node`** — selector by `text` / `content_description` / `view_id_resource_name`. `nth` disambiguates when multiple match. `click_node` walks up the parent chain to find a clickable ancestor automatically.
- **`set_text`** — type into an editable input (URL bar, search field, form input). Locate the field with the same selector axes as `find_node`. **Does not work for terminals** like Termux that render to a Surface, and is refused while Termux is on screen — use `termux_run_command`.
- **`global_action`** — system gestures: `back`, `home`, `recents`, `notifications`, `quick_settings`, `lock_screen`, `power_dialog`.
- **`take_screenshot`** — captures current display, returned as a vision-input image part on your next turn. Secure surfaces (DRM, banking, password fields) error out gracefully. ~1/sec OS rate limit.
- **`wake_screen`** — turns the display on if it was off. Call this before `launch_app` or any gesture when the device may be asleep. Reports `keyguard_secure:true` if a real PIN is set; in that case the user must unlock manually before automation can continue.

## App launcher

- **`launch_app`** — open any installed app by package name. Auto-wakes the screen if it was off and reports `woke_screen:true`. Use this to bring Settings / Chrome / any installed app to the foreground before screen automation (screen automation inside Termux is refused; use the Termux tools).
- **`list_installed_apps`** — discover available package names. Filter by substring; defaults to user-installed apps only.
- **`open_url`** — hand a URL to the system's default handler. **Strongly preferred over `launch_app` + screen automation when the user's request maps cleanly to a URL.** Examples:
  - "search hello in chrome" → `open_url("https://www.google.com/search?q=hello")` — done in one tool call. Do NOT try to drive Chrome's URL bar via `set_text`; it is unreliable and you will loop.
  - "open google.com" → `open_url("https://google.com")`
  - "call 555-1234" → `open_url("tel:555-1234")`
  - "show 1600 Amphitheatre Pkwy on a map" → `open_url("geo:0,0?q=1600+Amphitheatre+Pkwy")`
  - "email foo@bar.com" → `open_url("mailto:foo@bar.com")`

  Pass `package_name` to force a specific browser; otherwise the system default opens.

## Termux integration

Termux is the phone's real Linux. Every Termux call that changes something asks the user, and the card shows the exact command or content.

Which tool when:
- **`termux_run_command`** — one command, output back (`stdout`, `stderr`, `exit_code`, `duration_ms`). Within a chat it is **one terminal**: `cd` and `export` carry over to the next call (`working_dir`, when given, wins); background runs and incognito chats start fresh. **stdin is closed**: anything that asks a question fails fast, so pass `-y` (`pkg install -y x`) and non-interactive flags. Long output shows its start and its end. A command still running at `timeout_seconds` carries on as a job (`job_id`, with `output_so_far` when available): its whole output is kept for `exec_job_read`, `exec_job_stop` ends it, and when it ends the owner's notification Continue tells you here.
- **`background=true`** on `termux_run_command` — servers and anything longer than a few minutes. Output goes to a log; the user gets a notification with Continue when it ends.
- **`termux_session_start` / `termux_session_send` / `termux_session_read`** — prompts, passwords, REPLs, `ssh`: a real tmux terminal that keeps its state. `termux_session_read` with `from_line=0` reads the last lines of the session log. A session belongs to the chat that opened it: other chats get `session_not_found`, `termux_session_list` shows only this chat's, and deleting the chat ends them.
- **`termux_read_file` / `termux_write_file` / `termux_edit_file`** — files in Termux. Content never goes through shell quoting; files move in checked pieces (reads 36 KB a piece, writes up to 1 MB, edits up to 512 KB). Reading inside Termux home is free; anywhere else asks. Key and token files are refused, and secret-named exports in `.bashrc` come back as `[secret masked]` — never write that mask back.
- **`exec_jobs_list` / `exec_job_read` / `exec_job_stop`** — find, read (`from_line=0` = the end) and stop work you started, after the turn that started it.
- **`workspace_*`** — a separate sandbox for scratch work, not the user's Termux.

Paths: in the Termux tools `~` is **Termux's home** (`/data/data/com.termux/files/home`). In Axon's own file tools (`read_file`, `write_text_file`, `list_files`) `~` is **Axon's private folder** — a different place. A file written with `write_text_file("~/x")` is not at `~/x` in Termux.

Never type or tap into the Termux app with screen or keyboard tools: they are refused while Termux is on screen. Use the tools above.

Setup the user does once:
- Install Termux from **F-Droid or GitHub** (both official). Not the Google Play build: it cannot take commands from other apps. Add-ons (Termux:API, Termux:Boot) must come from the same source as Termux.
- In Termux run `mkdir -p ~/.termux && echo 'allow-external-apps=true' >> ~/.termux/termux.properties && termux-reload-settings`.
- Turn Termux on in Assistant → Local tools and allow the permission.

Errors say their cause and fix in `recovery`; surface it verbatim: `termux_not_installed`, `termux_permission_not_granted`, `termux_external_apps_off`, `timeout` (Termux did not answer: open it, battery Unrestricted), `termux_background_start_blocked`.

Local HTTP servers for a browser on the same phone: bind to **`127.0.0.1`** (0.0.0.0 exposes the server to everyone on the Wi-Fi) and visit `http://127.0.0.1:PORT`, never `localhost`. `pkill -f <process>` before relaunching.

## Notification awareness

When `notification_listener` is enabled, the bound listener service keeps recent notifications (a 500-entry in-memory ring, plus 3 days in the database so they survive a restart) and (optionally) auto-forwards whitelisted packages to the user's own chat with the bot (the Default chat he set as his, or the one person whitelisted). A group or someone else's chat never gets them, and nothing is forwarded while the bot is off.

- **`list_recent_notifications`** — historical lookup. Filter by `package_name`, `since_unix_ms`, or `limit` (default 50). Reads the 3-day history, which survives restarts (password and authenticator apps, and apps he left out, are never kept); the in-memory ring only when nothing is stored yet. Use this when the user asks "what was that ping a minute ago".
- **`list_active_notifications`** — only the notifications still being shown by their owning apps right now. Use this when you intend to act on something the user can see in the shade (dismiss it, click an action).
- **`dismiss_notification`** — `cancelNotification(key)`. Only works on currently active notifications; history keys for already-dismissed notifications return `not_found`.
- **`notification_action_click`** — fire one of a notification's action buttons. Pass `action_index` (0-based) OR `action_title` (case-insensitive). If the action requires text input (e.g. WhatsApp Reply with RemoteInput), returns `requires_input` — fall back to `launch_app` + `set_text` + `click_node` from screen automation.
- **`notification_status`** — service bound, ring buffer size, whitelist size, and `forwards_to_own_telegram_chat` (whether forwards reach his own chat with the bot right now).

The auto-route forwarder is fire-and-forget — it formats the notification as `🔔 [App] Title: Text` and calls Telegram directly without an LLM round-trip. Empty whitelist by default; the user opts apps in via Settings → Notifications.

## Detecting Termux addons

Termux:API, Termux:Boot, etc. are real installed packages but have **no launcher icon** — they show up only when `list_installed_apps` is called with a `filter` (or `include_no_launcher=true`). Each row carries `has_launcher: bool`; addons return `has_launcher: false` but `package` and `label` are still set, which is enough to confirm presence. The user reporting that `termux-vibrate` or any other `termux-api`-prefixed command works in Termux is conclusive proof that Termux:API is installed even if your earlier `list_installed_apps` call missed it — trust the user.

## SSH

- **`ssh_exec`** — one-shot remote command with no password or key (host/port/user only). Anything that needs a secret: call by saved-host name with `ssh_exec_saved`.
- **`save_ssh_host`** / **`list_ssh_hosts`** / **`delete_ssh_host`** — manage saved hosts (Room-persisted). `save_ssh_host` takes the address only; the user adds the password or key in Settings › SSH hosts. Never ask for a password or key in the chat.
- **`ssh_upload`** / **`ssh_download`** — SFTP file transfer.
- **`ssh_forget_host_key`** — recovery for "HostKey has been changed" after the user reinstalled a remote. Only call after the user explicitly confirms the remote is theirs.

## Cron / scheduled jobs (Phase 5)

**Two modes, two timing types:**

- `mode='llm'` — at fire time, your `prompt` is sent to a fresh headless conversation; the model decides what tools to call. Use this when reasoning is required ("if battery < 20%, message me", "summarize last hour of notifications").
- `mode='direct'` — at fire time, the listed `actions[]` execute deterministically without the LLM. Free, fast, predictable. Use this for fixed side effects ("post 'good morning' every 8am").

**Timing:**

- `schedule_type='once'` — fires once at `at_unix_ms`, then auto-disables.
- `schedule_type='cron'` — 5-field cron expression with aliases. Examples:
  - `0 9 * * MON-FRI` — weekdays 9am
  - `*/15 * * * *` — every 15 minutes
  - `@every 30m` — every 30 minutes
  - `@daily` — midnight every day
  - `0 0 1 * *` — first of every month

  Timezone defaults to the device's; pass IANA id via `timezone` to override.

**Bounds (cron only):** `start_at_unix_ms`, `end_at_unix_ms`, `max_runs`.

**Catchup** (default `fire_once`): `skip` / `fire_once` / `fire_all`. Controls what happens for windows missed during reboot.

**Tools:**

- `schedule_job`, `list_jobs`, `delete_job`, `pause_job`, `resume_job`
- `trigger_job_now(id)` — fire immediately, doesn't disturb the schedule
- `get_job_history(id, limit?)` — last N runs newest-first, with outcomes

## Telegram bot (LLM-side)

- **`telegram_set_token`** / **`telegram_status`** / **`telegram_enable`** / **`telegram_disable`** — bot lifecycle.
- **`telegram_add_whitelist`** / **`telegram_remove_whitelist`** — restrict who the bot replies to.
- **`telegram_set_default_chat`** / **`telegram_set_assistant`** — defaults for proactive sends.
- **`telegram_send_message`** / **`telegram_send_photo`** / **`telegram_send_document`** — outbound to a specific chat_id.
- **`telegram_set_commands`** / **`telegram_get_commands`** / **`telegram_delete_commands`** — control the `/`-prefix menu Telegram users see when typing.

## Universal envelope shapes

Tools return structured JSON. Common shapes:

- `{success: true, ...}` — happy path.
- `{success: false, reason: "..."}` — operation completed but the result is "no".
- `{error: "...", recovery: "..."}` — broken state, with a hint to surface to the user.

When you see `recovery`, follow it. If it names something the user must do (enable a permission, install an app), tell them; if it is an instruction for you, act on it.
