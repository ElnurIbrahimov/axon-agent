# Security hardening reference (2026-10-03; deep-10 update 2026-10-05)

Living register of the security model after the 2026-10-03 first-hand pass. Every claim
here is pinned by code or tests; update both when the model changes.

## 1. Approval tiers (tools)

Four name sets in `ToolApprovalDefaults` decide what a run may do:

| Tier | Meaning | Interactive | Headless ("unattended") |
|------|---------|-------------|--------------------------|
| `ALWAYS_ASK` | side-effecting / privacy-relevant tools | per-call approval (or Always-Allow where eligible) | auto-approved unless also in a lower tier |
| `NO_ALWAYS_ALLOW` | the argument is the blast radius (file overwrite/move/delete, zip/unzip, JS, MCP install, saved hosts) | asks; "Allow in this chat" and YOLO cover it; never a permanent Always | never runs |
| `CHAT_SCOPE_ONLY` | shell tools (`termux_*`, `shizuku_exec`, `ssh_exec*`, `workspace_shell`, `workspace_run_background`), device control, personal-data reads, browser actions on a signed-in page | per-call or "Allow for this chat"; never a permanent Always (a stored Always for them no longer counts) | per their other tiers |
| `UNATTENDED_FORBIDDEN` | must never run without a live channel | unchanged (per-call / Always-Allow) | never runs |

A shell tool's "Allow for this task" (`ToolApprovalDefaults.TASK_SCOPED_GRANTS`) ends when the turn
ends with nothing waiting for his answer, or after 15 minutes unused (`ToolApprovalAllowList`). In
long-task mode the rounds are one task: the grant lasts until the task ends (he ends it, it hits its
time, money or round limit, a round throws, or it stops on its own with nothing waiting). A provider
error that left no assistant reply does not end it: the grant then lasts until 15 minutes pass unused.
A `termux_run_command` that matches the host grammar (`HostGrantGrammar`: one bare curl or wget GET or
HEAD to stdout with listed options, optionally piped into one filter) offers "Allow <host> for this
task" instead: the same lifetime, bound to that exact host. ssh and every Termux session always ask.
A covered call runs clean: no chat prelude, `env -i` with a fixed minimal environment, curl with `-q`
first, wget with `--no-config --max-redirect=0`. Once anything since the grant was made would pause it
(outside text other than that host's own replies, any other shell call, any personal read), it stays
paused until he grants again; it never applies in someone else's turn, an unattended run or a turn
the app wrote. A write of curl's, wget's or ssh's config (by name, by folder, or `CURL_HOME`/`WGETRC`/
`XDG_CONFIG_HOME`) asks with a hold even under YOLO (fix rounds 1 and 2; [termux.md](termux.md), "Grants").

Relayed `mcp__` tools never get a permanent Always either: a server's tool text can change with
any sync (a changed tool is switched off until the owner turns it on again).

Wave 5 (controller ruling): after outside text every shell call that is not a pure read (a strict
allowlist, `ShellRisk.isPureRead`) and every Termux file write asks, even under YOLO; with no outside
text only literal start-up targets ask. Wave 7 made the allowlist strict: a command counts only by
its first word as typed (no assignment, wrapper or path in front), `less`/`more` are off it, and only
plain `$NAME` expansions pass; a start-up name in an unknowable target holds even with no outside
text. Residual, accepted: an oddly spelled start-up write the model makes on its own, with no
uncleared outside text in the chat, runs under YOLO; a hostile `.git/config` already on disk is a
known limit ([termux.md](termux.md)). B4 (2026-12-13): git is never a pure read after outside text
(T7; a read elsewhere needs `-c core.fsmonitor= -c core.pager=cat`), every raw-text check also reads
the quote-removed words and redirect targets, and a `/dev/tcp` or `/dev/udp` word or a variable in
a redirect target is never a pure read (T2). ShellRisk is frozen by a line budget
(`ShellRiskLineBudgetTest`); a new rule goes in an allow-list grammar (`HostGrantGrammar`).

Outside text pauses grants for the whole chat, not only the turn that read it. Once a page, an SMS,
a notification, a sub-agent's report, screen text from the quick tile (staged between
`[Screen context — App (package)]` and `[End of screen context]`), a forwarded Telegram message
(`[Forwarded from Name]`), a document, photo or video he attached, the provider's own web search (a
tool the provider ran itself, or a page it cited, on a reply), a listing, search or description of
his shared storage (`list_files`, `find_files`, `file_info` there; Axon's own `Documents/Axon` and
`Pictures/Axon` stay quiet), the output of a workspace background job that reached the network, or
another outside source reached the chat (`ShellRisk.untrustedSourceInChat`), chat and Always grants
on tools that send (`WRITE_REMOTE`), spend (`SPEND`), fetch a URL, go to an MCP server, or act
outward or last (`OutwardActions`, below) ask again (`ToolApprovalDefaults.asksAfterOutsideText`), in
that message and every later one, until he clears it. A refused call never counts (its output is
the app's own refusal).

He clears it with "I trust this chat" on the chip above the composer ("Outside text in this chat:
risky actions ask"); the tap is offered only while no reply is being written. On Telegram an approval
card in such a chat also offers "Allow + trust chat" (only from his own private chat with the bot,
like every Allow), and `/new` starts a clean chat. The tap saves `OutsideTextCleared(atMs)` on the
newest message with no unfinished tool call (never a reply parked on an approval): a tool call
counts again when it started after the tap (a re-run included), a part with no start time and the
outside text in a message of his count when their message comes after the marked one, or when the
marked reply is continued after the tap. A sub-agent's report or any new read after the tap brings
the chip back. A compaction summary carries the newest mark of the messages it stands for when they
held no uncleared outside text, and otherwise counts as outside text itself, so compacting (at the
start of a turn or in the middle of one) never drops the caution. The mark is saved with the chat
(no schema change): a restored backup brings it back with that chat. Rooms share one chip; unattended
runs are unchanged. The web remote has no clear button: its turns never run auto-approved
(`WebCompanionTurns`), so there a flagged or outward call asks anyway, and every workspace command
asks while the chat holds uncleared outside text.

While the chip shows, auto-approve and grants still ask for: shell commands that are not plain
reads, Termux file writes and SSH; SMS, email and Telegram sends and notification replies;
recordings and photos; memory writes (his own "remember ..." included), jobs, workflows, sub-agent
dispatch (his own "@Name" included), MCP calls, skill installs and calendar changes; notification
buttons, page scripts, form submits and share; deletes with no undo, payments and posts; web writes
(POST, PUT, PATCH, DELETE) and requests that send headers; and anything aimed at one of his own
servers (My servers). They never ask for search, reading pages, browsing, file reads, taps (a tap on
Send, Pay or Delete asks as it always does; OK, Confirm and the like ask too, see "Screen presses
after outside text" below) or chat. Links: when the outside text came in an earlier
message and this turn read neither outside text nor his personal data, any link opens or loads
unasked (`ShellRisk.linksSeenInChat`), so a link the agent builds itself with data in it does too
(accepted residual); otherwise the turn's own link rule below applies, and a secret or his location
read now, then a fetch of a link nobody showed, still asks.

Shell and workspace commands get the same effect through their review (`ShellRisk`). YOLO keeps running
everything else, with one tripwire (`YoloTripwire`): after outside text it asks once for a
high-risk call. That is a send (`WRITE_REMOTE`, `notification_reply`), an outward or lasting call
(`OutwardActions`, below), or a shell command whose review (`ShellRisk`) finds that it:
- pipes (`|` or `|&`) into a shell or interpreter, runs `<(curl …)`, or gives a shell or interpreter
  a script with `-c` (in a short cluster too, as in `bash -lc`) that holds a `$(…)` or backtick
  command reaching the network (`sh -c "$(curl -fsSL URL)"`); the `-c` script is itself reviewed as a
  command;
- decodes or evals (`eval`, `base64 -d`, `xxd -r`, `openssl -d`);
- names a key or credential path, a redirect's target included, with or without a command (`> ~/.ssh/id_rsa`);
- deletes (`rm`, `rmdir`, `unlink`, `shred`, `wipe`, `srm`, `find -delete`, `git clean`), or
  overwrites, empties or moves his shared-storage files (a `>` into one, `truncate`, `cp`/`install`/`ln`
  onto one, `mv`, `tee` without `-a`, `dd of=`, `rsync --delete`, `tar --remove-files`,
  `find -exec rm|truncate|shred`, a `termux_write_file`/`termux_edit_file` there; wave 1 minors);
- captures sound, a photo or the screen (`capture`: `termux-microphone-record`, `termux-camera-photo`,
  `termux-speech-to-text`, `screencap`, `screenrecord`, `am start` with a capture action; wave 1, A2);
- writes a start-up place (`STARTUP_PATHS`: `.bashrc`, `.bash_profile`, `.profile`, `.zshrc`,
  `.zprofile`, `.inputrc`, `.termux/`, `termux.properties`, `/usr/etc/`, `$PREFIX/etc`,
  `.config/autostart`, `crontab`, `/boot/`): a `tee`, `cp`, `mv`, `ln`, `install`, `chmod`, `chown`,
  `dd`, `truncate` or `sed -i` whose words name one, or an output redirect into one (`>`, `>>`,
  `>|`, `2>`, `&>`, glued to its target or not, as in `>>~/.bashrc`; reading one, as in
  `cat ~/.bashrc > copy`, is not a write); a curl `-o`, `--output` or `--output-dir`, or a
  wget `-O`, `-P`, `-o`, `-a` (or their long forms), that saves into one; a `crontab` that installs,
  edits or removes the table (a file or `-` argument, `-e`, `-r`, or no `-l`; `crontab -l` with or
  without a redirect only reads it); a `tar -C`/`--directory` or `unzip -d` that
  unpacks into one (these value options are read inside a short-option cluster too, where the first
  letter that takes a value takes the rest of the word or the next word, as in `curl -fsSLo x`,
  `wget -qP dir`, `tar -xzC dir`, `unzip -qd dir`; a folder value counts without its slash, so
  `-P ~/.termux` names `.termux/`); a `termux_write_file` or `termux_edit_file` to one; or, while
  the command runs in a start-up folder, a file it writes into that folder: an output redirect to a
  relative path, a `tee`, `cp`, `mv`, `ln`, `install`, `chmod`, `chown`, `dd`, `truncate` or
  `sed -i`, a curl `-o`, `--output` or `--output-dir` with a relative path or a `-O`,
  `--remote-name` or `--remote-name-all` without `--output-dir`, a wget whose `-O`, else `-P`, else
  the folder itself, or whose `-o`/`-a` log, is a relative path other than `-`, or a tar that
  unpacks (`x`, `--extract`, `--get`) or an unzip whose `-C`/`-d` is relative or missing. A command
  runs in a start-up folder after a `cd` or `pushd` to one within it (`cd ~/.termux/boot && wget
  URL`), when its `working_dir` is one, or, with no `working_dir`, when an earlier Termux command in
  the chat left the shell there (a chat's commands keep their folder from call to call; a background
  run starts fresh); a `termux_session_send` runs in one when an earlier send to that session, or
  the command it started with, left it there. A `cd` to a folder named from the root or home (`/`,
  `~`, `$HOME`, `$PREFIX`, `$TMPDIR`) decides where the shell is, a relative one (`cd boot`, `cd -`,
  `cd $D`) keeps it unless it names a start-up place itself, and a bare `cd` goes home;
- runs a file the agent wrote in this chat with `termux_write_file` or `termux_edit_file`;
- or sends data out (`ShellRisk.sendsOut`): `ssh`, `scp`, `sftp`, `rsync`, `nc`, `ncat`, `netcat`,
  `socat`, `telnet`, `ftp`, `lftp`, `mosh` or a `/dev/tcp`/`/dev/udp` redirect; `git push`; a curl
  `--data*`, `--form*`, `--json`, `--upload-file`, `--url-query`, `-d`, `-F`, `-T`, a header read from
  a file (`-H @file`) or `-X` POST, PUT, PATCH or DELETE (short options read inside a cluster too,
  where the first letter that takes a value takes the rest of the word or the next word, as in
  `-sXPOST`, `-sX POST`, `-sH @file`, `-sd @file`); a wget `--post-data`, `--post-file`,
  `--body-data`, `--body-file` or `--method`; a curl or wget whose words, other than where the file
  lands (an output option's value or a redirection target), carry `$(…)`, a backtick or a `$VAR` other than `$HOME`, `$PREFIX`, `$TMPDIR` and `$PWD`;
  or a curl or wget link that nothing vouches for (below) and that carries data, meaning a query or
  a fragment of 4 or more characters, or any such link once a personal-data read ran. A link is any
  `http(s)://` word, or a word in a link's place (not an option or its value, not a redirection or
  its target, not a local path) that names a host, such as `x.example/c?d=1`, which both tools fetch
  over http. The same is read inside `$(…)`, backticks and `sh -c "…"`.

The shell review is a heuristic guard, not a complete shell parser. It catches the common forms
listed in this section; a heavily obfuscated command can still get past it, and the real protection
against those is YOLO off or the approval card.

The review splits a command into simple commands at `;`, `&`, `&&`, `||`, `|`, `|&` and newlines
outside quotes; a `|` or `|&` that ends a line pipes into the command on the next line, past any
empty lines and here-document body in between. Only an unquoted, unescaped `<` or `>` is a
redirection: it ends the word before it (`s.sh>~/.bashrc` is `s.sh`, `>`, `~/.bashrc`), a digit run
that is the whole word so far or a `&` right before it belongs to it (`2>`, `&>`, `2>&1`), and the
word after it is its target. A quoted or escaped one (`-H ">"`, `\>`) is an ordinary word, so the
word after it is still read. A parameter, old-style arithmetic or arithmetic expansion (`${…}`,
`$[…]`, `$((…))`) stays whole in its word up to its matching close (nesting counted; a bracket inside
`'…'` or `"…"` or after a backslash, as in `${x:-'}'}`, does not count), so a `<`, `>`, `;` or space
inside it (`${PWD/>/}`) is not the shell's; so does an arithmetic command, `((…))` at the start of a
word whose inner `(…)` is closed by `))` (`(( x = 1 << 2 ))`, `for ((…))`), while `((rm x); ls)` is
two subshells. Inside double quotes a backslash escapes only `"`, `\`, `$`, a backtick and a newline
(which it removes), so `"\""` is one quote and does not end the quoting; inside `$'…'` a backslash
escapes any character, so `$'\''` is one quote too (`$$` is read as a pair, so in `$$'\'` the quote
is a plain one). Outside quotes a backslash before a newline joins the two lines (`env FOO=1 \` then
`curl …` is one command); before a CR it escapes only the CR, so after `\` and a CRLF line end the
next line is a new command. A `#` starts a comment only at the start of an unquoted word, so `''#`
and `a#b` are words. A here-document's body (`<<EOF` up to the line `EOF`; `<<-` strips leading
tabs; a quoted delimiter too; a here-string `<<<` has no body) is data and is skipped, unless the
command it belongs to, or one that command pipes into on the same line, is a shell or interpreter
(`sh <<EOF`, `cat <<EOF | bash`): then the body is read as commands on its own, so a quote in it
ends with it. The delimiter and its line are compared without a trailing CR, an empty delimiter
(`<<''`) ends at the first empty line, and a body whose delimiter line never comes is read as
commands. The command a simple command runs is read past a subshell's or a group's opening
(`(rm …)`, `{ rm …`), a keyword that opens a clause (`if`, `then`, `elif`, `else`, `do`, `while`,
`until`, `!`), assignments (`X=1`), and the wrappers `sudo`, `env`, `nohup`, `setsid`, `time`,
`exec`, `command`, `busybox`, `nice` and `timeout` with their own options, numbers and durations
(`timeout 5`, `nice -n 5`, `sudo -u root`).

Headless runs are never stopped by it. YOLO is his switch on the phone: a turn the web companion
started or resumed (a message, an edit, a regenerate or an approval from the browser) asks as if
YOLO were off, and a sub-agent it dispatches inherits no web tools from YOLO (`WebCompanionTurns`).
Only what he does himself clears the mark. That is a message with `ownerTyped`: the app's composer
(a send, an image edit, or a note that steers a running turn or answers its waiting approval, and a
steering note left over when the turn ends), voice, Quick Ask, the assist overlay, the browser's mini
chat, a reply typed under a chat or cron-job notification, his Continue tap under a finished Termux
command, or a Telegram message. In the app, his edit, regenerate, Continue of a reply and "ask
another member" clear it too. His approval in the app, a sub-agent's report, an automation and a
job posting into the chat keep it. The mark lives in memory only: after a restart a chat is
unmarked until the browser acts on it again.

`OutwardActions` is the one list both use: acting as him (`notification_action_click`,
`dismiss_notification`, `run_js`, `browser_eval_js`, `browser_submit`, `share`, `resume_media`),
lasting changes (jobs, resumed jobs, workflows, trusted apps, MCP servers, skill installs and exports,
directory grants, saved SSH hosts, NFC writes, `subagent_dispatch`), a memory
`create` or `edit`, any tool whose name sends, deletes, removes, forgets, posts or replies, camelCase
included (`sendEmail`), and an MCP tool that pushes, merges, uploads, comments or creates-or-updates
(except `delete_file`, `batch_delete` and `post_notification`,
which keep an undo or leave nothing lasting, and the shell tools, which `ShellRisk` reads), and the
link calls below.

What vouches for a link (`ShellRisk.seenThisTurn`): his own words (screen blocks and forwards left
out) and a search result's own links (`items[].url` and `images[]` of `search_web`, not the
provider's answer or the pages' passages) vouch for any link; what a web tool returned (pages,
`search_web` without its answer, the browser) vouches only for a plain link, one with no query and no
fragment of 4 or more characters. A link that carries data is vouched for only by his words or a
search result's own links: when its fragment has 4 or more characters the whole link must appear
there, fragment included; when only its query carries data, a fragment shorter than 4 characters is
dropped and the rest must appear. A plain link is compared without its fragment, and a trailing slash
never counts. The model's own words and every other tool's output (an echo, a file, the
clipboard, an SMS) vouch for nothing. Then:
- an opener (`browser_open`, `open_url`, `download_file`, a `play_media` source or artwork link)
  counts for any link nothing vouches for;
- a web read (`web_fetch`, `web_extract`, `scrape_web`) counts when it writes (POST, PUT, PATCH, DELETE), sends request headers,
  or fetches any link this turn did not show, host and path matched exactly (T1, 2026-12-13): its host name and path carry data as
  well as a query (`https://<data>.example/v/<data>`), and an earlier message's outside text does not
  vouch for a read (`OutwardActions.readsUnseen`); curl and wget follow the same rule (above);
- once a personal-data read ran in the turn (`ShellRisk.readsPersonalData`: SMS, notifications,
  contacts, call log, email, a clipboard read, `keystore_decrypt`, a file in his shared storage, his screen
  through `read_window_tree`, `find_node` or `take_screenshot`, `get_location`,
  `calendar_query`), a web read, curl or wget of any link nothing vouches for counts too, and so do
  the page actions `browser_type`, `browser_click`, `browser_click_and_read`, `browser_select` and
  `browser_press_key`.

So "search, then open the result" and "read a page, follow its plain link" keep running. The turn starts at his last message, or earlier while that is only
a go-ahead such as "ok, go on", "davam et" or "давай" (`ShellRisk.turnStart`). This rule is used
while this turn itself read outside text or his personal data; when the uncleared outside text came
only in an earlier message, every link counts as vouched for (`OutwardActions.Seen.allLinks`), and
writes and headers still ask.

File deletes (`delete_file`, `batch_delete`) refuse shared storage and its main folders, chat
attachments and the trash bins (`PathSafetyGuard.checkDeleteFloor`, also applied to move sources
and overwritten destinations), and move everything else into `files/agent-trash` for 7 days
(`AgentTrash`). An overwrite (`write_text_file`, `write_binary_file`, `copy_file`, `move_file`,
`batch_copy`, `batch_move`, `unzip_file`, `zip_files`, `ssh_download`) keeps the file it replaces
in the same trash first (`AgentTrash.keepBeforeReplace`, `keepStreamBeforeReplace` for a
content:// document, `moveIn` for a move's old destination), and the single-file tools say where
(`replaced_to_trash`); when that copy fails, that file is not replaced (`trash_failed`). An
existing target is replaced only with `overwrite=true`, a content:// document that holds data
included (`ReplaceCheck.kt`); a local file that `zip_files`, `ssh_download` or a copy from a
content:// source replaces also passes the delete floor.

Headless contexts = cron jobs, direct-mode fires, workflow runs, sub-agent/skill-test runs
(consumers: `ChatService`, `DirectModeActionRunner`, `WorkflowEngine` — all read the single
`allowedUnattended()` predicate, so a tier change propagates everywhere at once).

2026-10-03 additions to `UNATTENDED_FORBIDDEN`:
- file mutations: `write_text_file`, `write_binary_file`, `delete_file`, `move_file`,
  `copy_file`, `batch_copy/delete/move`, `zip_files`, `unzip_file`, `create_directory`,
  `scan_media`, `save_ssh_host`, `delete_ssh_host`
- PII reads: `list_contacts`, `search_contacts`, `list_sms_inbox`, `search_sms`, `list_call_log`
- sensors: `record_audio`, `speech_to_text`, `take_photo`
- research egress: `deep_research`

2026-10-05 (deep-10 round) additions to `UNATTENDED_FORBIDDEN`:
- `keyboard_press_key` (Enter in the focused field of another app, through accessibility;
  same class as `tap`/`set_text`). The other agent-keyboard tools were removed on 2026-12-08
  with the companion keyboard app.
- accessibility screen text: `read_window_tree`, `find_node` (the text sibling of
  `take_screenshot`, which is already locked; interactive stays free, matching it)
- precise location: `get_location`
- workspace file mutations: `workspace_write_file`, `workspace_edit_file`,
  `workspace_create_folder` (headless workspace READS stay free)
- device-state mutators: `set_wallpaper`, `set_torch`, `set_brightness`, `set_volume`, `vibrate`
- `generate_bug_report` (logcat ZIP writer), `ssh_forget_host_key` (TOFU state),
  `nfc_read_tag` (foreground reader session)

Deliberately still allowed headless, with rationale:
- file READS (`read_file`, `list_files`, `find_files`, `file_info`);
- FIXED-destination egress: `search_web` (the user's own configured providers; scheduled
  research depends on it) and `get_weather` (Open-Meteo; plain city string). The earlier
  wording "the egress class stays closed" overstated this and is corrected here:
  arbitrary-destination egress (`web_fetch`/`web_extract`/`scrape_web`/browser writes/
  `deep_research`) stays closed, fixed-destination egress remains open by design;
- local reads that power scheduled digests: `get_wifi_info`, `get_telephony_info`,
  `read_sensor`, `conversation_search`, `recent_chats`, `memory_search`;
- media transport controls (`play_media` / `pause_media` / `seek_media` / ...) — deliberate
  alarm/audio use; and intent hand-offs (`open_wifi_settings`, `show_location_on_map`,
  `create_calendar_event`, `create_contact`) that only open a system surface.

What the tiers close: a scheduled prompt steered by content it reads back can no longer
write/delete files, pull contacts/SMS/call-log, capture mic/camera, read the focused field
or the live screen's text, drive the IME, escape with precise location, or fan out research
fetches with no human in the loop.

## 2. Encryption at rest (preferences stores)

`PrefsFileCipher` wraps the prefs DataStore files in AES-256-GCM:

```
file bytes = MAGIC("RKHUB1\n") || iv(12) || ciphertext(+128-bit tag)
```

- Key: `AndroidKeyStore` alias `rikkahub.prefs.v1`, generated on first use, device-bound,
  non-exportable, no user-auth requirement (headless boot can read settings).
- Wired stores: `settings`, `telegram_bot`, `video_gen` (all via
  `encryptedPreferencesDataStore(...)`, same file path + migrations as before).
- Legacy plaintext files still read (no MAGIC ⇒ pass-through); `PreferencesEncryptionMigrator`
  runs once per store at startup (flag key `enc_v1`) to rewrap them.
- Undecryptable file (lost keystore key, tamper, bit rot): renamed to
  `<name>.preferences_pb.undecryptable-<ts>`, defaults served, logged — never a crashed or
  wiped app.
- Already encrypted before this change (unchanged): Codex/Gemini/Grok credential stores
  (own AES-GCM files) and `SkillSecretsStore`.

**Device-bound caveat (backup/restore).** The raw copies of `telegram_bot` / `video_gen` /
(never-restorable) `settings` in a backup archive can only be decrypted on the device whose
keystore key wrote them. After a factory reset / reinstall / new device, a raw restore of
those files lands as defaults (file moved aside), so Telegram bot token and video-gen keys
must be re-entered — except that an archive exported with the credentials toggle now also
carries portable `portable-datastore/*.json` snapshots of `telegram_bot` / `video_gen`
(deep-10 03-F1); the next launch re-applies them through the stores so the local key
re-wraps them. The raw `.preferences_pb` copies alone still cannot decrypt cross-device.
Same-install rollback restores are unaffected (key still present).

## 3. Network (cleartext policy)

`network_security_config.xml` carries the explicit policy: cleartext permitted at base
config, because endpoints are user-configured LAN/self-hosted services (Ollama box, NAS
WebDAV, S3-compatible, custom OpenAI-compatible URLs); the embedded web server's LAN mode is
HTTPS through its own TLS front. All first-party provider + OAuth endpoints are https in code, and since the 2026-10-11
round (P3-2) they are also PINNED to HTTPS in that file (`domain-config
cleartextTrafficPermitted="false"`): a cleartext downgrade for those hosts is now
impossible even if a future change regressed a URL. NetworkConfigPinningTest keeps the
pinned list in sync with the provider sources. The base config stays cleartext-permitted
for user-configured / LAN endpoints only.

The embedded web server's session cookie is `HttpOnly; SameSite=Strict`, plus `Secure` in
Wi-Fi mode (served over HTTPS); localhost-only mode leaves `Secure` off.

The named transport clients (codex / grok / gemini account flows) derive from the shared
client, so they use the in-app proxy and appear in the request log ring like chat traffic. The ring masks credential-shaped headers, query parameters and body
fields, including the OAuth `client_secret`, `refresh_token`, `code`, `device_code` and
`code_verifier`. MCP keeps its own client (servers are often LAN-local) and logs the same way.

Redirects: OkHttp drops only `Authorization` when a redirect changes host. The shared client's
`CrossOriginCredentialGuard` network interceptor strips every credential-shaped header
(`x-api-key`, `x-goog-api-key`, cookies, `*-token`, ...) from a hop whose origin differs from
the call's original request; metadata calls use `awaitCredentialSafe` for the same rule.

Tool egress through a proxy: the proxy, not the phone, resolves the target, so `GuardedDns`
never sees the name. `withEgressGuard` checks proxied hops itself (`checkProxiedHost`): a
single-label name, `localhost` and LAN suffixes (`.local`, `.lan`, `.home`, `.internal`, ...)
are refused (his listed servers aside, see "My servers"), and other names are resolved on the phone and refused when private. A name the
phone cannot resolve is left to the proxy, an accepted residual for a proxy inside a LAN.

## 4. Accepted risks register

- **Provider egress is inherent**: prompt content reaches the configured LLM provider; that
  is the product. Mitigations: provider choice, incognito/private conversations, cost caps.
- **Exported quick actions** (P3-1, 2026-10-11): SCREEN_CONTEXT / ASK_CLIPBOARD / VOICE /
  NEW_CHAT / QUICK_ASK / OPEN_RECORD_REVIEW / OPEN_RUNS accept intents only from the
  system, this app, a launcher, or the shell (same gate the camera shortcut uses);
  ACTION_SEND / ACTION_PROCESS_TEXT stay open by design (cross-app share surfaces). Screen
  capture additionally refuses to run while the device is locked (the assist path's rule).
- **Prompt-injection framing**: tool results and web content are data, never instructions;
  the UNATTENDED tier + approval gates are the enforcement (an injection can at most steer
  an interactive run into asking a human for permission). Headless egress tools are all
  locked, so a poisoned page cannot exfiltrate without a live channel.
- **WebView file access** (`allowFileAccess` + `file://`→`file://` sub-resources) is required
  by skill viewer pages; model-driven navigation is scheme-blocked at the tool layer
  (`browser_open` accepts only http/https/about), and file reads into chat are blocked the
  same way. Skill JS `allowed_hosts`, when declared, hard-refuses other hosts. A skill page
  navigates only over https (and with `allowed_hosts` only to its origin or a listed host), and the
  trigger with its data and secret goes once, to the entry document only (T8).
- **FileProvider** exposes the whole `filesDir` by name, but shares are explicit
  (`getUriForFile` per share) and grants are per-URI to the receiving app only. Since the
  2026-10-11 round (P3-3) the provider itself is `GuardedFileProvider`, which refuses to
  open any path `CredentialPaths` denies (datastore / databases / backups / browser-profile
  / mcp / …) - the same list the web file route and agent file tools enforce, applied at
  the single boundary every content:// read crosses.
- **Files that load into later prompts** (2026-11-16). The generic file tools (write, copy,
  move, delete, mkdir, zip/unzip destination and entries, `ssh_download`) may read but never
  change `files/skills/**`, `files/forge/**`, a workspace's `linux/` root or any `AGENTS.md`
  under `files/workspaces/**` (`PathSafetyGuard.checkWrite`, refusal code `path_protected`).
  Since 2026-12-22 this holds for the app's own `content://` addresses too; before that the
  content branch checked only the credential list, so `content://<app>.fileprovider/upload/skills/...`
  went around it. `ContentUriSafetyGuard.checkOwnProvider` turns such an address into the real path
  behind it and runs the normal guard (`check` to read, `checkWrite` to write or extract, plus
  `checkTreeWrite` and the delete floor to delete, move away or replace). An address whose root the
  provider does not serve is refused, the app's own documents provider (`<app>.documents`) is never
  written through (use the workspace path), and `GuardedFileProvider` applies the same write rule
  itself as the last line. A move to a `content://` target checks its local source like any other
  move. Without this rule, one approved or "Always allowed" `write_text_file` could
  plant instructions in every future system prompt, past the skill-install card that asks
  even in YOLO. The workspace's own tools keep their per-call card for these paths, and a
  workspace write to `AGENTS.md`, `~/.agents` or `/skills` now asks even in YOLO
  (`workspaceCallWritesPromptFile`). The AGENTS.md prompt block calls those files project
  notes that never override the safety rules or the owner. Wave 1, B6: an AGENTS.md reaches the
  prompt only when its sha-256 is one the workspace file tools wrote or he confirmed (his own
  edit, or "Load it" on the workspace page after "AGENTS.md changed outside Axon"); the
  workspace's `/skills` and `/upload` are fresh read-only copies per command like `/download`
  (writes discarded), `/upload` with only the calling chat's attachments. Wave 3: `/tool_outputs`
  is a copy too, his own workspace terminal binds the same copies, an approved edit of an AGENTS.md
  keeps it trusted only if it already was, and "Load it" shows the first 40 lines of every changed
  AGENTS.md (per-folder ones included) before trusting exactly that text.
- **LAN web companion** (section 3): HTTPS with a self-signed certificate checked by fingerprint.
- This is a **local-only fork**: no upstream push, releases are local tags + built APKs.

## 5. Verification pointers

- `ToolApprovalDefaultsTest` — tier membership + the 2026-10-03 lock list; interactive
  grants untouched; headless reads stay free.
- `FileCipherTest`, `EncryptingOkioSerializerTest`, `EncryptedPreferencesStoreTest` — wrap
  round-trip, at-rest bytes contain no plaintext, legacy upgrade, migrator idempotency,
  keystore-loss rename-aside.
- Quick manual check (rooted/debug only): `settings.preferences_pb` starts with `RKHUB1\n`
  and contains no readable strings; on a release install, verify Settings → providers still
  list configured keys after upgrade (that exercises the real keystore round-trip).

## 2026-10-30 review fixes

One local commit per fix on `my-agent`; each has a behaviour test that failed on the old code
(exceptions noted).

- **Approvals.** Shell tools take chat-scoped grants only (`CHAT_SCOPE_ONLY`). Telegram approval
  buttons work only for whitelisted senders, offer no Always, show the full arguments (or send
  them as a `.json` first), and a tap targets the pending part. Handing a crew chat's board item
  to a helper is `subagent_dispatch` with `task_id` (B7; `room_delegate` is gone), under the
  dispatch's own floors. Browser read
  and navigation tools are `UNATTENDED_FORBIDDEN` and refuse callers from another conversation.
- **Hardline floor.** Recursive deletes of shared storage (`/sdcard`, `/storage/emulated/0`,
  DCIM, Download, ...) and `pm clear` / `pm uninstall` without `-k` are refused, quoted paths too.
  tmux `send-keys` accepts named keys only, and editing keys leave the line "unknown" until a
  `C-c` / `C-u`.
- **Web reading.** Background page reads (web_extract's render rung, deep research) render in a
  separate `background-reading` WebView profile with no logins and no third-party cookies, or not
  at all. A page cannot steer the foreground browser to `localhost`, local-only names, or names
  resolving to private addresses. Research refuses private IP sources before connecting, marks a
  run "partial" when no page was opened and names the unopened sources in the report, and
  neutralises the prompt's source fences in page text. Every page-driven browser result carries
  the untrusted-content header. Skill pages are served from https origins; file access stays off.
- **Providers.** Generated-image URLs reach only public hosts or the provider's own host. Balance
  checks keep the API key on its host across redirects. Codex/Gemini/Grok sign-in files are
  written atomically and a file that could not be read is set aside, never overwritten; Grok and
  Codex refresh single-flight outside the account lock, and Codex retries once on a 401.
- **Settings at rest.** Only a failed integrity check or a missing/invalidated key sets an
  encrypted preferences store aside; a keystore error is a temporary read failure. Decryption never
  creates a key, and a set-aside store comes back when its key works and nothing replaced it.
- **Backup and restore.** The incognito scrub of the archived database now actually runs (it sat
  in requery's corruption-handler block and never executed - not JVM-provable, see the commit);
  incognito attachments, images and tool outputs stay out too. Restore does not hand live secrets
  to an object whose endpoint the archive changed, never restores the external-automation trust
  list, and refuses an archive that would fill storage. Export stops at restore's size limits.
- **Web companion.** The token signing key is salted from the first server start. MCP server URLs
  that carry credentials are masked in the settings stream and in credential-free backups.
- **Workflows.** The notification smart filter fails closed and says once when it cannot judge.

## 2026-10-31 Termux additions

- **Termux file tools.** `termux_read_file` / `termux_write_file` / `termux_edit_file` pass content
  base64-encoded as positional arguments to fixed scripts (never as shell text) and refuse key and
  credential paths (`.ssh`, `.gnupg`, `.env*`, `*.pem`, `.git-credentials`, ...). Reading inside the
  Termux home needs no approval and asks anywhere else (shared storage, `~/storage`); writing and
  editing ask every time or per chat. None runs unattended.
- **Background job finish signal.** A detached `termux_run_command` ends with `am broadcast` to the
  exported `ExecDoneReceiver`. A broadcast counts only for a running job and only with that job's
  one-time token (compared in constant time), so another app cannot mark work finished or fake an
  exit code. The notification's Continue button posts one message to the job's own chat; the
  receiver behind it is not exported. Incognito runs keep no record and send no signal.
- **Every Termux command asks** (with YOLO off; under YOLO only the tripwire asks, section 1). A
  read-only auto-approve existed briefly (2026-10-31) and was removed: an allowlist of
  multi-purpose binaries cannot prove a line only reads
  (`git grep -O<cmd>`, `rg --pre`, `tree -o` and globbed credential paths all passed it). The
  hardline floor still runs first; unattended runs still cannot use Termux.
- **Workspace writes to `/skills` ask.** `/skills` is the live skill store (an `auto_load`
  SKILL.md lands in every system prompt), so it is not a no-approval writable root like
  `/workspace` and `/tmp`.


## 2026-11 review fixes

From the 2026-11-06 deep review (plan Phases 0, 1, 4 and 7). Each fix has a behaviour test.

- **Chat files.** Deleting a chat removes only files the app owns (`upload/`, `images/`,
  `videos/`, `tool_outputs/`), never an original a tool pointed at (`show_image` on `/sdcard`).
  Deleted files sit in `chat-trash/` for 10 minutes so Undo brings them back; incognito chats
  skip the trash.
- **Web API.** An approval answer reaches the phone-tap gate after the chat is loaded (an
  unloaded chat answered 409 instead of skipping the gate). Sent and edited messages cannot carry
  client-built tool, reasoning or file parts: media must come from `upload/` or already be in the
  message. Requests whose `Host` is not an IP, `localhost` or `*.local` get 421 (DNS rebinding).
- **File tools.** copy, move, delete, the batch tools, zip and unzip check every path in a tree
  (canonical paths, at most 50,000 entries), not only the top one; `ssh_download` checks its local
  target; the document reader refuses credential paths; WebView cookie folders are denied.
- **Approval floor.** `get_location` always asks. `subagent_dispatch` grants per chat only, so an
  Always grant cannot make a child agent's reads free. `save_ssh_host` refuses
  to overwrite without `replace`. The hardline guard also checks `ssh` stdin.
- **Voice.** "No, don't do it" and other negations deny. Approval needs an exact short "yes", and
  risky (not unattended-safe) tools always need a tap.
- **Workspace.** Writing `AGENTS.md` asks (it lands in every prompt); writes through a symlink in
  the rootfs ask. Termux reads re-check the resolved path, and the credential list grew
  (shell histories, `rclone.conf`, `.pgpass`, `.vault-token`, ...). `exec_job_read` refuses
  terminal-session jobs. Sub-agent list/get/cancel see only the caller's own runs.
- **Untrusted output.** Shell, local-file, sub-agent and MCP results carry the untrusted header.
- **Workflows.** A model-written workflow cannot carry a `recorded_grant`; the grant hash covers
  when / for_each / retry / on_error / timeout, and the approval card shows them.
- **MCP.** The read-only switch and per-tool approval switch take effect; an `isError` result is
  reported as an error; tools that appear after the first sync start disabled; total tool text is
  capped at 64,000 characters.
- **Artifacts and previews.** The CSP is always added (a page's own policy can only narrow it) and
  also blocks forms and `<base>`. Inline code previews get the CSP and their own origin. Render
  with WebView now loads its libraries from the app (`assets/html/vendor/`), not a CDN.
- **Skills.** Deleting or reinstalling a skill clears its secrets. JS skills have no WebRTC and no
  DNS prefetch.
- **Scheduled jobs.** `edit_job` validates the merged job like `schedule_job`; a job runs as the
  assistant that scheduled it; `max_runs` is clamped. The parked-approval notification shows the
  (redacted) arguments it would run.
- **Smaller leaks.** Debug HTTP logs redact auth headers and key query parameters; Cherry Studio
  import logs provider names only; the connect sheet masks a pasted key; sharing a provider warns
  that the key is inside, hides the QR until tapped and keeps the payload out of its screen-reader
  label; a credential redirect keeps its key on a same-host http to https upgrade; Zhipu-style keys
  are not mistaken for hostnames; the notification forwarder ignores its own forwards.
- **Tasker / MacroDroid.** Android reveals the launching package only when the launcher opts in,
  so these callers pass a secret `token` extra instead (created on the assistant's Local tools
  page, never backed up, never shown to the model, compared in constant time). A RUN_TASK ends
  with `completed`, `cancelled` (he stopped it; it was `aborted` before 2026-11-29), `blocked` (the
  safety floor or the unattended rule refused a tool, named in `message`) or `failed`
  (`externalRunEnd`).

- **Incognito and scope.** An incognito chat's research leaves no stored run, and incognito
  callers cannot start planned or background research. `research_digest` always runs a digest,
  never deep research. `check_token_usage` reads only the caller's own assistant's chats. An
  incognito turn does not mark memories as used, and a sub-agent started from an incognito chat
  is incognito too. Background-cost rows of an incognito chat stay out of backups.
- **Journal.** The nightly page reads only the owner's own chats: scheduled-job, Telegram,
  sub-agent, skill-test, Forge and external-automation chats are left out, and so are chats of an
  assistant whose memory is off or kept apart. Only an assistant on shared memory sees the journal.
- **Sub-agent teams (batch 4).** A roster agent's "reads the web" grant gives its runs the GET
  page-read tools only (`web_fetch`, `web_extract`, `scrape_web`; headless runs never write), and never
  together with the owner's private data: an agent whose memory is on, or whose tool list holds a
  private read (memory, chats, files), gets no web grant at all, and a listed scope drops the page
  reads beside a private read. `@Name` of his own roster agent in his own latest message is his
  consent to that one dispatch (`ToolApprovalDefaults.OWNER_REQUEST_CONSENT`): not a room peer, an
  app-made turn or a sub-agent's report; not the shared library or `@everyone`; not a call that
  passes its own tool list; cancelled by outside text in the chat he has not cleared; the grant scope stays chat-only and
  the dispatch never runs unattended. A child chat's scopes (headless with no approval channel,
  unattended-only, tool scope, step cap, persona) live in memory, so anything that sends into an
  existing child must go through `SubAgentChildGate.resume`, which re-applies them all and refuses
  to send otherwise; a run that lost its process comes back as "Interrupted" and is never re-sent.

**Residual risks.**
- The CSP cannot stop top-level navigation (`location = ...`) out of an artifact. Since 2026-12
  the app-only WebView drops a navigation he did not tap; a tapped one first shows its host and
  the start of its URL in an in-app sheet and leaves only on Open (see "Pinned approvals",
  residual risks).
- An `AGENTS.md` planted before this fix stays in place: check existing workspaces once.
- The caller token is a shared secret. A macro that sends it as an implicit intent, without
  setting the target package, can be intercepted by another app.

## 2026-11-28 deep sweep

- **Lock screen.** A web companion delete or settings change cannot be approved from the locked
  phone: Android 12+ asks for the unlock before the Approve tap goes through, and the receiver
  refuses one that still arrives locked (Deny works locked). Telegram `/screen` refuses while the
  phone is locked, with the notification shade open, on a password or authenticator app
  (`ScreenRecorder.SENSITIVE_PACKAGES`) or when the app on screen cannot be named, and each
  screenshot it sends leaves a notice on the phone.
- **Locked chats at a cold start.** The AI's chat reads (recent chats, the all-assistants recent
  list, message search) wait up to 5 seconds for the stored locked list and return nothing if it
  never loads (`LockedChats.awaitLoaded`): an empty list read before the settings loaded used to
  count as "nothing is locked".

## Pinned approvals (2026-12, his decision 1)

A scheduled job he created may act while he is away beyond the unattended tier only through
pins he made on it. Threat in one line: notifications, SMS and email are outside text, so a run
that reads them must not be able to make any outward call except the app's own delivery to his
Telegram chat and the exact pinned calls.

- **What can be pinned** (`ToolApprovalDefaults.PIN_EXACT_TOOLS` / `PIN_READ_TOOLS`): one exact
  call of `web_fetch` (GET, a URL, no body; a `{{key:NAME}}` placeholder is pinned as written) or
  `termux_run_command`, bound to its canonical arguments, so an added or changed argument is
  refused; or a read of the "personal data reads" family (notifications, SMS, contacts, call log,
  email) with any arguments.
- **Who pins.** Only the job page's "Allowed while you're away" (`PinnedApprovalsVM`), after his
  fingerprint or device PIN (`authenticateOwner`). Candidates are only what he approved once: an
  approved parked call of that job (`cron_approvals`, status approved) or a literal action of a
  direct job. No tool file may reference the pin store (`noToolReferencesPinnedGrantRepository`).
  Settings › Privacy & safety › Pinned approvals lists every pin with Revoke and Revoke all.
- **Signature and voiding.** `PinMac`: HMAC-SHA256 with the Keystore key `axon_pin_mac_v1` over
  owner kind, owner id, kind, tool, canonical arguments and the job's content hash
  (`jobContentHash`: mode, prompt, canonical actions, ask policy, delivery, assistant, whether
  the "brief" tag is set (it adds his day context), every schedule field, run caps; not name,
  description, other tags, enabled or counters).
  `ScheduledJobRepository` revokes a job's pins on any write that changes the hash (the job
  page, `edit_job`, the ask switch) and on delete; `validPinsFor` deletes any row whose MAC fails
  or whose hash is stale when the job fires. A cap-deferred one-time job moves its time, which
  voids its pins too.
- **Backups.** No archive carries `pinned_grants` (`DatabaseBackup.PIN_TABLES`, every archive,
  the local pre-restore copy included); a staged restore's database is wiped of pins; any applied
  restore leaves `pins-wipe-pending`, and the next pin read wipes them all.
- **Fire time.** `CronJobWorker` gives the run its valid pins: exact pins via
  `HeadlessConversations.grantTool(..., pinned = true)`, reads via `grantToolName`. The prompt lists
  each exact pin word for word. A direct job's action runs when `allowedInDirectJob` passes or it
  matches a pin. Keys fill in an unattended run only for its exact pinned `web_fetch`
  (`webFetchKeyedCallGate`); a parked run's one-time approval is not a pin.
- **Sealed runs.** Any pin seals the run (`HeadlessConversations.markSealed`): a read pin reads
  his personal data, and an exact pin (a keyed fetch, a Termux command) can too, so a pinned
  job's away-power is exactly what he pinned.
  `ToolApprovalDefaults.allowedInSealedRun` allows READ_ONLY tools, the unattended keeps except
  `research_digest` and `show_location_on_map` (they send a query out), `tool_search` and
  `get_weather`; with its pinned reads
  and exact pins that is all it sees and all it may run. `search_web`, any other fetch, every send
  and a one-time approval are refused, and a refused call fails instead of parking
  (`parksOnBlock`). The model is called without its built-in provider tools (provider search,
  URL context: `modelForRun`), and so are a compaction summary made during the run
  (`compactionModelFor`) and the chat title made after it (`titleModelFor`, the seal read when
  the turn schedules it), since they run server-side outside every app gate; the other
  post-turn helpers (memory and commitment extraction, distillation, the answer check) and the
  planning pass do not run for a headless run at all, and the memory relevance check is skipped
  in a sealed run (`runsMemoryRelevanceCheck`; every recalled memory stays); a custom
  request body he wrote (`customBodies`) is his own config and is not policed. Remote Markdown
  images in any reply wait for a tap (`GatedMarkdownImage`).
- **Delivery.** `deliver_to = telegram`: after a successful run `TelegramOwnerDelivery` sends one
  plain-text message, `[<job name>]` then the reply, capped at 3,500 characters, previews off, no
  attachments, always to `TelegramBotConfig.ownerChatId()`; at most 30 a day. The result is
  recorded in `scheduled_job_runs.delivery` (`sent`, `skipped_no_owner_chat`, `skipped_daily_cap`,
  `failed`), never in `outcome`. `telegram_send_message` stays refused unattended.
- **Tasker.** `RUN_JOB` (extras `job_id`, `token`) fires that job through its own run, pins
  included; a free-text `RUN_TASK` never gets pins. While automations are paused, RUN_JOB is
  refused (`automations_paused`, with a callback). RUN_JOB needs the token on both entry points,
  even from a trusted package (`token_required`); RUN_TASK keeps the package-or-token rule.
- **Workflows** keep `RecordedGrant` (no pins). Workflow pins are v2: actions without templates
  only, checked on the resolved arguments.

**Residual risks.**
- `get_weather` stays allowed in a sealed run: its city goes to the fixed weather provider.
- **Model-written pages** (the ```html preview card, its full-screen view, artifacts, mermaid
  diagrams). Fix round 1 locked navigation and requests; fix round 1 alone did NOT close the
  no-tap leak: WebRTC, WebSocket, EventSource, beacons and DNS prefetch never pass the request
  interceptor, and the CSP meta went after the first `<head` the model wrote (a commented
  `<!--<head>-->` or a `<header>` defeated it). Fix round 2 also left a route around both: a
  card could navigate its own WebView, with no tap, to a bundled asset page on the app origin
  (`/assets/…/dashboard.html?data=…`), a document with neither the CSP nor the guard, and that
  page put `?data=` into its DOM as markup. What holds now (fix rounds 2 and 3):
  - every such page goes through `withArtifactCsp`, which writes `<!doctype html>`, the CSP meta
    and the sink guard (`WEB_SINK_GUARD`: WebRTC incl. webkit/moz names, WebSocket,
    WebSocketStream, WebTransport, EventSource and sendBeacon defined away;
    `x-dns-prefetch-control: off`) at the very start of the document, before any model text
    (`ArtifactCspTest.cspAndGuardAreFirstWhateverTheHead`, `standardsModeWhateverPrecedesTheDoctype`);
  - app-only WebViews also run the guard at document start in every frame through
    `WebViewCompat.addDocumentStartJavaScript`, where the WebView supports it (registration
    pinned in `PlatformHardeningTest`);
  - navigation: the top page is only ever the document the app loaded. A main-frame navigation he
    did not tap is dropped, and so is one to the app's own origin, tapped or not. A tapped one
    elsewhere (any tap can be turned into a scripted navigation) shows its registrable domain in
    bold, its parsed host (never userinfo) and the first 80 characters of its URL in an in-app
    sheet. It goes to his browser only on Open, and the first one wins while the sheet is open
    (`AppOnlyWebViewClientTest`);
  - requests: every request but the app's own assets (and `data:`/`blob:`) gets an empty 204. No
    asset is served as the top page, and no `.html`/`.htm` asset is served at all
    (`AppOnlyWebViewPolicyTest`, `AppOnlyWebViewClientTest.assetHtmlFrameFromModelPageRefused`);
  - the mood tracker's dashboard builds its list from DOM nodes, not markup.
  Still residual: on a WebView without document-start scripts, a same-origin `about:blank` child
  frame has fresh constructors the page-level guard did not touch; the workspace HTML preview,
  opened on purpose from the file editor, is not locked; the research report's print view
  (his tap) loads its own HTML without these guards.

## My servers and web_fetch writes (2026-12, his decision 4)

He lists his own machines in Settings › Network › My servers; the built-in web tool may reach them
only in runs he is present for. Threat in one line: a page, a message or a planted list must not
turn the agent into a way into his LAN, and nothing unattended may reach it.

- **Entries** (`MyServers.parse`): an exact name, `*.suffix`, an IP or a CIDR range; an entry covers
  every port of its host. Refused: every address (`0/0`), IPv4 wider than /16, IPv6 wider than /48,
  loopback, link-local (169.254.169.254 included), multicast, "any" and the rest of 0.0.0.0/8,
  `localhost` and the cloud metadata names, 100.64.0.0/10 ranges wider than /24 (the carrier's NAT;
  Tailscale devices go by IP or MagicDNS name), and a star over a public suffix (`*.com`,
  `*.ts.net`; a star over a LAN-only suffix such as `*.lan` or `*.home.arpa` is fine). A stored list
  is checked again whenever it is read, so a restored or planted list passes the same rules, and the
  page shows a stored entry it drops as "Not used" with the reason (`MyServers.status`).
- **Present** (`isInteractiveCaller`, the one check for My servers, web_fetch writes and keys): an
  in-app chat, or his own private Telegram chat with the bot (the chat whose id is
  `TelegramBotConfig.ownerChatId()`, marked in `OwnerDirectChats`). Not present: cron, workflows,
  sub-agents, `RUN_TASK`, `RUN_JOB`, a pinned `web_fetch`, another whitelisted person's chat or a
  group, any turn someone else started (`ToolInvocationContext.othersTurn`, see "Other people"
  below: a room bridged to someone else's chat too, even while he types in it), and any turn the
  app started itself (the room standup, a job's, worker's or Termux result's
  turn: `HeadlessConversations.beginAppTurn`, held for exactly that message's job; a Telegram message
  from a chat that is not his carries the same flag on the queued message, `QueuedMessage.notPresent`,
  however long it waits). A call that parks for approval carries its turn's presence in the saved
  tool part (`turn_present`), and whatever resumes it (his tap, a Telegram Allow, an ask_user answer,
  an automatic deny) runs the rest of that turn the same way, after a restart too
  (`ChatApprovalController`). A call parked before that stamp, in a chat bound to a Telegram chat
  that is not his, resumes not present. A background sub-agent's report, or a background team's
  join, into the chat of a turn he was not present for runs not present too: read when the run is
  dispatched (`SubAgentEngine.parentNotPresent`, which also counts a chat bound to a Telegram chat
  that is not his), kept in memory only, since a report is never kept across a restart.
  Presence is also the one check for his personal data: in a turn he is not present for, every
  call `requiresPresence` names, decided on the name and the arguments, fails at once with
  `not_present`. It covers: the "personal data reads" family (email, SMS, notifications,
  contacts, call log); his screen (`take_screenshot`, `read_window_tree`, `find_node`), a
  decrypted secret (`keystore_decrypt`), his location and his
  calendar; a clipboard read (`clipboard_tool` with `action=read`); a search or list of his other
  chats (`conversation_search`, `recent_chats`: `PRESENCE_ONLY`); editing his calendar
  (`CALENDAR_EDITS`: `calendar_add_event`, `calendar_update_event`, `calendar_delete_event`); authoring his automation
  (`AUTOMATION_AUTHORING`: `schedule_job`, `edit_job`, `trigger_job_now`, `pause_job`,
  `resume_job`, `delete_job`, `workflow_create`, `workflow_update`, `workflow_set_enabled`,
  `workflow_run`, `workflow_delete`; a job made in someone else's turn would run as his own,
  so it is refused before anything is written); and a file in his shared
  storage read, listed, found or described (`read_file`, `termux_read_file`, `list_files`,
  `file_info` on `path`, `find_files` on `root`, under `/sdcard`, `/storage/`, `content://`,
  `~/storage/`, `/mnt/sdcard`, `/mnt/user/` or `/data/media/`), decided on the path the tool
  opens: for the app's file tools `~` is the workspace and the path is resolved like the tool
  resolves it (`PathSafetyGuard.canonicalize`: symlinks, `/proc/self/root`, `..`; a relative path
  counts from the root), for `termux_read_file` against Termux's home (`~/`, a relative path, `.`
  and `..`), where `~/storage` and `/data/data/com.termux/files/home/storage` (or
  `/data/user/0/…`) are his shared storage. A file in the workspace is not covered. The refusal reads
  "Only the owner can ask for this, in the app or in their own Telegram chat."; no card reaches anyone,
  nothing parks, and YOLO does not
  bypass it (`personalReadRefused`, checked in the generation loop before any grant and again on a
  resume). A scheduled job's read pin is checked first, so its sealed run reads as before (only
  the family can be pinned), and a job run refused this way fails visibly ("not_present: <tool>: a
  job reads this only with a read pin (job page › Allowed while you're away)", the ledger row
  failed, the failure notification and the auto-pause apply; `cronRunEnd`) instead of parking or a
  quiet success. A run that also parks another call keeps the refusal on its parked row ("awaiting
  approval: <tool>; not_present: …"), and the run resumed by his approval still ends failed and
  names the read (`runRefusedRead`); a run that timed out or failed anyway keeps its outcome, with
  the refusal appended; a park whose approval expires keeps the read too, with "the parked approval
  expired before it was answered" appended, and ends failed with the failure notification
  (`expireAwaitingApproval`, `closeExpiredRun`). His own automation's unattended run (one `HeadlessConversations.mark` set
  up: a job, `RUN_JOB`, `RUN_TASK`, a Forge draft or a skill test; never a sub-agent child, and a
  workflow never reaches it) keeps the unattended tier for the rest, so the daily brief still
  reads his calendar. A shell command that reads the same data (`termux-sms-list`, a `content query`) is
  not covered here, and in someone else's chat no shell runs at all ("Other people"). Only he can
  allow anything from Telegram: an Allow (once or for this chat) from any chat other than his own
  private chat with the bot is answered "Only the owner can allow this" and the card stays pending,
  whatever the tool (`telegramApprovalRefused`), `/pending` resends in a bridged room included;
  with no owner chat set no chat can, and a Deny works from any chat.
  `OwnerDirectChats` lives in memory, so his own private chat is marked his again when the bot
  starts and on any tap or ask_user answer from it (`isOwnerDirectChat`; never a room, whose mode
  is read from the conversation, from disk at start-up: `remarkOwnerDirectChat`); a card waiting
  there across a restart still runs when he allows it.
- **Other people: a safe list only** (his decision, 2026-12-03). When someone other than the owner
  talks to Axon, it may only chat, search the web, read public pages, check the weather and draw
  charts on screen; nothing touches his phone, files, accounts or home servers, and nothing spends
  his money. Such a turn (`isOthersTurn`, next to `isInteractiveCaller`) is one whose conversation
  is bound to any Telegram chat that is not his own private chat with the bot: another person's
  chat, every group, a room bridged to one (/room can bridge a room to his chat and someone
  else's; any chat not his counts), and every app-written or sub-agent turn in it; with no owner
  chat set, every Telegram chat (fail closed; a failed lookup counts too). Never `isOwnerChannel`
  alone: that is true for groups. The app, his own bot chat and the app's own turns in his
  conversations (a standup in a room bridged to nobody, Termux "Continue" in his chat, his jobs,
  workflows and sub-agents) are not one and keep the rules above.
  - **The list** (`OTHERS_SAFE_TOOLS`, default deny): `search_web`, `web_fetch`, `web_extract`,
    `get_weather`, `render_chart`, `get_time_info`, `update_plan`, `tool_search`, and `room_pass`
    (a room member staying quiet or reacting with an emoji; it reads and changes nothing).
    `OthersSafeListPolicyTest` keeps every member READ_ONLY or a reviewed web read, never a spend,
    a write, device control, privileged, a personal read or `PRESENCE_ONLY`.
  - **Assembly**: the model is offered only the list (`ChatToolAssembly`, for a reply and for
    Re-run; the generation loop again after it adds the memory tools and `update_plan`), so
    `tool_search` finds nothing else, and the fast-path router never answers there.
  - **Execution** (defence in depth): a call to anything else, a tool added later included, fails
    at once with `not_present`, "Only the owner can use this. Here I can chat, search the web and
    check the weather." No card, no park; YOLO, a chat grant and an Always grant don't bypass it
    (`othersCallRefused`, checked after the safety floor at the proposal, again on a resume of a
    parked or replayed call, and on Re-run).
  - **The safe tools' limits there**: `web_fetch` and `web_extract` GET or HEAD only, no
    `{{key:…}}` (refused at the proposal), public hosts only (inside the tools such a turn is never
    present: `ToolInvocationContext.othersTurn`, so no writes, no keys, no My servers);
    `web_extract` without `render` (a rendered page runs a stranger's script on his phone);
    `render_chart` without `save_png`.
  - **The provider**: the model is sent without its built-in image generation (it spends his
    money, `modelForRun`); its built-in search and URL context stay.
  - **The prompt**: one line says someone other than the phone's owner is talking and what this chat may do,
    naming nothing of his; the turn runs with memory and "Reference recent chats" off and without
    the continuity note or an intention of his, so his memories and his chat list never reach it.
    His workspace reminder (its AGENTS.md notes and path) is left out, a photo is never sent to his
    OCR model (it reads "[Image]" for a model that can't see), and `{device_info}` and
    `{battery_level}` in his assistant prompt read empty.
  - **Nothing they say is kept as his**: no memory or commitment extraction and no continuity
    record after such a round (a room bridged to someone else included, headless mark or not), and
    their lines are not his style samples.
  - **The bot's own paths** (no model): outside his own chat only `/start`, `/help`, `/?`, `/new`,
    `/reset`, `/clear`, `/stop` and `/cancel` run (`OPEN_BUILT_INS`, default deny: a built-in added
    later is his alone); every other built-in (`/screen`, `/room`, `/pending`, `/model`, `/doctor`,
    `/status`, …) answers "Only the owner can use this." and nothing runs. Their `/start` and `/help`
    name only what they may use. Every button but an approval card's is refused there
    (`telegramCallbackRefused`: the model picker, the doctor's repairs, ask_user), and so is a typed
    ask_user answer. Their `/stop`, or the auto-cancel on their new message, in a room or a
    conversation another chat is bound to stops only that chat's own turn, never his room's reply
    or his sub-agents (`stopsOwnTurnOnly`). Their photos and files go to the app's cache
    (`cacheDir/telegram_inbox/<chatId>`), never his shared storage, and the note leaves the paths
    out. Old room bridges are not removed (ruling): the rules above make them harmless.
  - **Who counts as him**: `ownerChatId()` (Default chat, else the one whitelisted person).
    Changing it (`telegram_set_default_chat`, `telegram_add_whitelist`,
    `telegram_remove_whitelist`, `telegram_set_token`) asks every call, YOLO or a chat grant
    notwithstanding, and is never remembered (`ASK_EVEN_IN_YOLO`, `NO_ALWAYS_ALLOW`). His apps'
    notifications go only to `ownerChatId()`. With no owner chat set, every refusal sent to Telegram
    (and the model's refusal) adds "(Set your own chat as Default chat in Settings › Telegram.)".
- **Policy** (`EgressPolicy.myServers`, `egressPolicyFor`). A hop may reach a private address only
  when the run is present, the hop's host as written is listed, the chain's first host was listed,
  and no hop before it left his listed servers (`recordHop`). A name entry allows whatever private
  address it resolves to, never loopback, link-local or multicast; an IP or range entry only a URL
  that writes that literal. So a public page can't redirect into his network, a listed server can't
  redirect to an unlisted private host or bounce through a public page into another listed one, and
  an unlisted name answering with a listed IP (DNS rebinding) is refused. `GuardedDns`,
  `withEgressGuard` (`checkEgressHop`: literal, proxied and direct hops, the address a reused
  connection reaches included) and `web_fetch`'s literal pre-check all use it; a call with no host
  to start its chain is public-only. Each call builds its own resolver, so calls never share a
  connection.
- **Keys over http.** A filled `{{key:NAME}}` goes over plain http only to a listed server the run
  may reach, on a direct connection to the private address it resolved to (`cleartextKeyRouteAllowed`:
  no proxy, no public answer from split-horizon DNS, no public IP he listed), on every hop; anywhere
  else it is `key_requires_https` and nothing is sent. For such a call the resolver keeps only a
  listed host's private answers (`keyedCleartextDns`), so a NAS that also has a global IPv6 address is
  dialled on its private one.
- **Other reach.** The headless browser in his Telegram chat checks every load that goes through
  WebView's request path (`shouldInterceptRequest`), top page or sub-resource, against the run's
  policy bound to the page on top (`headlessLoad`, `topHost`). `browser_open` clears the top host,
  replaces the old page with about:blank and waits for it to start before it puts the opened host on
  top (`openHeadlessPage`, `blankTop`); after that only a checked top-frame load moves the top, and a
  server redirect (`shouldOverrideUrlLoading`) or a page start only narrows it. So a public page on
  top can't load anything from his servers through that path; a URL that doesn't parse, or a
  non-http scheme other than about:, data: and blob:, is refused. The render reader and the in-app browser stay
  public-only. An MCP server's own configured host resolves privately only when it is also on My
  servers (`mcpServerEgress`); a private IP literal never goes through the resolver. One
  exception: a configured MCP server named `localhost` or `*.localhost` (Termux on the phone)
  connects to loopback. The MCP resolver never asks DNS for a localhost name; it answers 127.0.0.1
  and ::1 itself (`mcpDns`, RFC 6761). So a hostile network can't point `tools.localhost` at a
  public host or his LAN. Loopback is let through only for a configured server's own name. web_fetch
  still never resolves to loopback. Such a server's tools count as his own for YOLO's tripwire.
  `download_file` follows the same policy: a pre-flight (`downloadTargetRefusal`), then the file
  comes through the guarded client into a temp file and only then into Downloads, in a background
  worker (`DownloadWorker`, which checks the link again) so the turn goes on (T3), so every
  redirect hop and every resolved name is checked. `play_media` gets the pre-flight for its
  source and artwork links, plays only a path or a file, content or http(s) uri in any case, and
  hands the player the URL a link's redirects end at, followed through the guarded client
  (`prepareMediaSources`). The guard itself is one copy in `:common`
  (`me.rerere.common.net`, E8), with the app's My servers and MCP rules and `:ai`'s provider host
  layered on it.
- **Writes.** `web_fetch` speaks GET, HEAD, POST, PUT, PATCH and DELETE. The last four write:
  refused when he is not present (`write_blocked_unattended`), outward for the grant pause and YOLO's
  tripwire, never covered by "Allow in this chat" (`chatGrantCovers`), and the card says "Send
  DELETE to nas.lan /api/…" (with a port that isn't the default). Without YOLO each one asks; under
  YOLO a write asks once after outside text. A pinned `web_fetch` stays GET.
- **YOLO.** After outside text, a web read or link opener aimed at a listed host asks once
  (`YoloTripwire.callsMyServer`), even for a link the turn showed, and so do a click or keystroke on
  a page of one (`BrowserController.pageHost`) and any tool of an MCP server on his network
  (`privateMcpToolPrefixes`).

**Residual risks.**
- WebView resolves names itself after the check, and a server-side redirect inside WebView may not
  pass back through `shouldInterceptRequest` (to be checked on the emulator, Z4); `play_media`'s
  player also resolves again and follows redirects itself. Those checks are pre-flights.
- WebSocket connections and service-worker fetches never pass through `shouldInterceptRequest`, so a
  page in the Telegram browser can open a WebSocket to, or have a service worker fetch from, a host
  on his network. Not blocked here: a service-worker client is global to his browser profile, so
  refusing private targets there would also break his own LAN apps in the in-app browser (Home
  Assistant's frontend uses one), and a WebSocket guard would mean injecting a script into every
  page. Any page the Telegram browser shows can do this, public or listed; the top-host check does
  not apply to them. Keepalive requests (`sendBeacon`, `fetch` with `keepalive`) that the old page
  sends as `browser_open` replaces it are checked when WebView's request thread reaches them, which
  can be after the opened host is on top, so they may be judged against that host (or, if WebView
  never passes them to `shouldInterceptRequest`, not checked at all). Recreating the WebView in
  `blankTop` would not close this: such a request is meant to outlive its page.
- Without YOLO's tripwire (no outside text), a write to his server under YOLO runs unasked.
- A `.local` (mDNS) name may not resolve through Android's resolver; the page says to add its IP.

## Email over IMAP, read-only (2026-12, his decision 2)

One account in Settings › Connections › Email; three tools read it. Threat in one line: mail is
other people's words, and the app password opens the whole mailbox.

- **The password.** Sealed with `KeystoreAesGcm("axon_email_v1")`, bound (GCM associated data) to
  the host, port, security and user it was saved for, so an entry pointed at another server opens
  nothing (`EmailAccountStore`). No Keystore: nothing is saved. It is never a tool argument, a
  result or a log line (`EmailToolsTest.passwordNeverInResultsOrLogs`, with the library's own
  logging fully on); a failure reaches the model as a code, never the server's text.
- **The connection.** TLS from the first byte (993) or STARTTLS required; the certificate must
  name the host (`checkserveridentity`); TLS on 143 is refused; no SASL; 20 s timeouts; no protocol
  trace (`EmailSession`).
- **Read-only.** The folder is opened with EXAMINE and only UID SEARCH and UID FETCH follow, bodies
  with BODY.PEEK, so nothing is marked read, moved or deleted (`EmailReader`,
  `imapTranscriptReadOnly`). Only a message's text part is downloaded; attachments and inline
  images are named from its structure, never fetched; HTML becomes text with Jsoup (nothing it
  names is loaded) and a link shows as "label (domain)".
- **Policy.** REMOTE_READ in the "personal data reads" family: asks in a chat ("Allow in this
  chat" at most), never unattended except through a job's Email read pin, which seals the run
  (see Pinned approvals). Results are outside text (`ToolResultProvenance` source `email`), so
  grants pause and YOLO's tripwire trips after one, and a read counts as personal
  (`ShellRisk.readsPersonalData`), so any unvouched link after it asks.
- **The morning brief.** The job page offers "Email" beside Notifications and SMS
  (`PinReadGroup.EMAIL`). With it pinned, the Daily brief's run is sealed and told to include
  unread email (`DailyBriefJob.emailStep`, added at fire time, so the stored prompt and its pins
  stay as they are); with `deliver_to=telegram` the app, not the model, sends the brief to his chat.
- **Backups.** Only a credentials backup carries the account, opened
  (`portable-datastore/email_account.json`), and the next launch re-seals it; an untrusted (WebDAV/S3)
  restore drops it; plain archives never have it (`backup-secrets-portability.md`).
- **Residual.** Outlook.com and Microsoft 365 take only OAuth over IMAP, which is not built; Gmail
  and Yandex take an app password.

## Offline documents (2026-12, coordinator decision 5)

`make_document` (PDF, DOCX), `make_slides` (PPTX) and `make_spreadsheet` (XLSX) build real files in
`DocEngine`, an offscreen WebView with nothing to reach:

- **Page.** `engine.html` on its own origin (`axon-docs.appassets.androidplatform.net`), CSP
  `default-src 'self' data: blob:; script-src 'self'; style-src 'self' 'unsafe-inline';
  connect-src 'none'; form-action 'none'; base-uri 'none'; object-src 'none'; frame-src 'none';
  worker-src 'none'`. There is no inline script, so Markdown or HTML the model writes into a
  document (rendered with `innerHTML` for a PDF) cannot run.
- **Requests.** The interceptor serves only the engine's files (the engine, docx, PptxGenJS,
  ExcelJS, the bundled markdown-it/KaTeX, Mermaid, Chart.js, KaTeX CSS and fonts, the app's three
  fonts) and answers 403 to anything else; every navigation is dropped; file and content access
  are off; `WEB_SINK_GUARD_JS` runs first (a script tag and, where supported, at document start).
- **Output.** One bridge method, `deliver(seq, b64chunk, last)`, in order, capped at 25 MB. Kotlin,
  not the page, picks `Documents/Axon/<sanitized name>.<extension fixed by format>`: dot-only
  path parts dropped, control, bidi-format and reserved characters removed, at most 80 characters,
  never an overwrite (" (2)"), written through MediaStore.
- **Pictures** only from this chat's own files and `Documents/Axon` or `Pictures/Axon`
  (canonical paths, `PathSafetyGuard` first); web addresses are never fetched.
- **Policy.** WRITE_LOCAL, family "document makers": no approval (`INTERACTIVE_AUTO_APPROVE`), so
  each maker refuses `not_present` by itself in a turn he is not present for (`isInteractiveCaller`:
  a Telegram group, another person's chat, a room bridged to others, a turn the app wrote, no
  context) before anything is read, drawn, counted or saved; never unattended
  (`UNATTENDED_FORBIDDEN`); 30 files a day, reserved in one step and shared with render_chart's
  `save_png`, which follows the same presence rule.
- **PDF.** The rendered page is printed through `android.print.AxonPdfPrinter` (the print
  framework's layout/write callbacks; their constructors are hidden in the SDK) straight to a
  file, with no dialog.
- **Save as PDF and exports.** "Save as PDF" on a reply preview or an artifact prints the page
  already on screen (its own CSP and sink guard) through the same printer into Documents/Axon. The
  research report's PDF goes through the document engine (no network, no dialog), not a WebView
  without the app-only client. The chat HTML export renders Markdown with raw HTML shown as text,
  pictures as their alt text (an exported file loads nothing) and safe links; formulas are KaTeX
  MathML from the engine.

## Screen presses after outside text (2026-12)

What a press would hit is read from the live screen (`SensitiveTargetProbe`) by one function,
`pressTarget`, for tap, long_press, click_node and swipe: the pressed control's own text and its
own description, each; with neither, the first labelled non-clickable node inside it (three levels);
with none, its view id after the "/" (`com.example:id/send_button` reads "send button"). A tap and
the probe share one tap point (`tapPointPx`), a click_node is judged on the control it really clicks
(`selectedNode`: node_id, or by/value with match and nth, then the clickable ancestor), and only
controls under the point count toward the probe's 600-node cap. Send, Pay, Delete, Accept, Allow
and Call ask with a hold every time, as before.

While outside text from anywhere but his phone's own screen is in the chat and not cleared
(`SensitiveTargets.cautiousFor`: `ShellRisk.untrustedSourceInChat` with `skipOwnScreen`), a tap,
long press, click or a swipe that does not move also asks on OK, Confirm, Yes, Continue, Proceed,
Approve and Authorize (with their Azerbaijani and Russian words; labels of up to four words, so
"Yes, it's me" counts), and on a control with no text, description, labelled child or id. Those
cards take a plain Allow, not a hold. "His own screen" means what the screen tools and the quick
tile read, which includes a Chrome page or a WhatsApp message open on it: a chat that only looked
at the screen does not get the wider list. Scrolling, moving swipes, back and home, launch_app and
set_text stay free.

The press is read again at resume, right before the call runs, and inside the tool on the point or
node it resolved itself (`pressRefusal`, with `ToolCallScope.approvedTarget` and `pressCautious`);
a different button, or a commitment nobody approved, is refused. A call approved as OK / Confirm
or an unlabelled control stays judged with the wider list, so "I trust this chat" tapped while its
card waits does not turn the approved press into a refusal. A press run outside the agent loop (a
saved workflow, Re-run) carries no approval and is refused when it would land on one. scroll's
sideways fallback swipe is refused where it would cross a row of the phone, contacts or messages
app (`row_swipe_refused`).

The built-in browser follows the same rule since 2026-12-22 (`BrowserPressProbe`): browser_click,
browser_click_and_read, browser_submit and an Enter by browser_press_key are in `PROBED_TOOLS`. A
read-only script asks the open page which control the call would press (the button around a clicked
icon, the submit button of the form Enter is in) and for its labels; they go through
`SensitiveTargets.classify`, and the site's host stands where the app's package would. A form with
card fields, or a payment provider's frame in it, counts as a payment whatever its button says.
A real button counts by its first three words however long it is ("Pay $45.99 with Visa ending
1234"). Search boxes, cookie banners, text fields and plain links whose headline merely holds such a
word stay quiet, also when they count clicks with an inline onclick; a word that deletes counts on a
link too, and a link that acts by itself (data-method, data-turbo-method, data-confirm, hx-..., or no
web address) is judged as a button. The tool checks once more
right before it clicks (`ownedBy`), which is also what a Re-run gets. The page is untrusted: its
answer is only a label (120 characters, hidden characters written out). A page that does not answer
within 2 seconds asks and the card says so; that Allow holds when the page then turns out to say
something harmless. A hostile page can still lie about its own button; the rule covers an agent
steered into a real one. The tools do not reach inside frames, so neither does the check.
The card that asks also stands on the in-app browser's own screen, over the page
(`BrowserWaitingCard`): leaving that screen closes the page, and the approved press is then refused.
Both screens draw `PendingToolCard`, so the rules are in one place. Over the page a card takes no
answer in its first 0.7 seconds, and its place swallows taps for half a second after the last card
has gone: a tap meant for the page, or for the card before, never answers or presses anything. Stop
on that screen also closes the call that waits. A browser task may run for a few minutes from
browser_open, and waiting for his answer counts; any answer of his in the chat the page belongs to
starts that time again (`reopenBrowserWindow`). Not for a scheduled run, the chat it left behind, a
turn he was not there for, or a refusal the app gave by itself. The button and the site are still
read again before the press.

B4 (2026-12-13) screen and listing fixes:
- An action whose window's app can't be read (a screen change under way) is refused with
  `screen_not_readable` instead of going through; a window whose root can't be read is never judged
  by the cached foreground app (T6).
- The guarded Settings pages also cover developer options, wireless debugging, VPN, Private DNS,
  default apps and "Device & app notifications", by title in English, Azerbaijani and Russian, and
  `launch_activity` refuses those pages' activities by class name (`ScreenTargetGuard.launchRefusal`).
  Save in Settings and "Set as default" anywhere hold like Allow (T5).
- A screen read's "Always" covers the app stamped on the call when it asked (its `ApprovalPoint`),
  not the screen at tap time, which is Axon itself; a read the 8-hour app grant alone approved reads
  only that app's window (`ScreenReadGrants`). No app grant covers `take_screenshot`: its pixels hold
  every window, so a screenshot keeps asking and its "Always" is a chat grant (T9).
- `mcp_list`, `mcp_get` and the other MCP control results show each server's URL with query
  values, user info and opaque path segments masked; mcp_update given that masked URL back keeps the
  real one (T4).

## Crew helpers (2026-12-15, B7)

- **Crew tasks.** A read item for one of the lead's seats runs as that crew member's helper: a
  sub-agent child, unattended, under its seat's scope (`SubAgentChildGate`), its board row claimed
  for the run before it starts. Everything else is an attended turn with approvals. Helpers never
  run in someone else's turn, a turn the app wrote, or an unattended run. "Crew task: …" is his
  consent for the task's seats, "only when named" ones too; nothing else changes about dispatch.
- **Helper Termux (RT-T, his decision).** A helper may run `termux_run_command`, shell-line mode only,
  for a command the dispatching chat's own grants cover: "Allow for this task" on the tool or
  "Allow <host> for this task" (a stored Always grant never covers a shell). The decision is the
  main chat's own (`shouldAutoApproveTool`, `grantPaused` with the shell review and outside text in
  either chat, `hostGrantCovers`), YOLO left out, read live at each call and never keeping his grant
  alive. The safety floor still denies first. Anything else answers "Not run: this command would need your
  approval, and helpers can't ask. Ask the lead to run it in the chat." with no card and no
  notification; a start-up or client-config write is refused by the unattended block before it
  could park. No grant there, no shell; no shell beside a web grant (an armed shell counts as a
  private read); the dispatching chat is read from its session or the saved chat, never an empty
  placeholder; no other Termux tool for a helper. `HelperShell`; `HelperShellTest`,
  `HelperShellScenarioTest`.
- **Helpers' words are outside text.** Their results reach the lead and attended turns through the
  board; each step's helper results (and a 1:1 review) also go into the chat as a hidden record of
  sub-agent reports, so the grant pause, YOLO's tripwire and a later helper's shell see them until
  he taps "I trust this chat". A crew task's cue and that record are never his typed words nor
  where his turn starts (`CrewNotes.isCrewNote`).
