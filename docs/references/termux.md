# Termux

How Axon runs things in Termux, and what the person approving each call sees.

## Approvals

Every Termux call that changes something asks first. The ask shows what will run, not just the
tool's name:

- **Card.** `termux_run_command`, `termux_write_file`, `termux_edit_file`,
  `termux_session_start` and `termux_session_send` have their own card. It shows:
  - the whole command or content, in a scrolling monospace box;
  - the line count;
  - the working folder, file path or session;
  - for an edit, both the replaced text and the new text;
  - for session input, whether Enter follows and which keys are sent.
  The two workspace shells (`workspace_shell`, `workspace_run_background`) use the same card body:
  the whole command, its folder, "background" and what the review flags. Every other tool's card
  shows the arguments its line cuts or leaves out in the same scrolling box, secrets masked
  (`wholeArguments` in `ui/components/message/tools/WholeArguments.kt`).
- **Hidden characters.** Characters that render as nothing or reorder a line are written out as
  `⟨U+XXXX⟩`, with a red count above the box. That covers control characters, bidi overrides,
  zero-width marks and tag characters. Source: `data/ai/tools/ShellApprovalText.kt`.
- **One-line surfaces** (the notification shade, the web phone confirmation, a parked cron
  run's notice):
  - A Termux command may be approved there only when it is one plain line of 120 characters or
    fewer, in Termux's home, with no working folder or background run.
  - Anything else says "open Axon to read it".
  - The web API answers `approve_in_app`.
  - A `workspace_shell` command follows the same rule (no `cwd`); a background run is never
    approved there.
  - ssh, Shizuku, file writes and edits, `skill_export_to_termux` and `termux_read_file` are never
    approved there. Their in-app cards show the command, host and stdin, or the path.
  - The web confirmation is bound to the call: the tool, the end of its call id, and the
    command's first line.
  - A cron notice may approve only what an expanded notification really shows: at most 600
    characters and 10 lines. Secrets are masked and hidden characters written out.
  - Sources: `ShellApprovalText.approvableOutsideApp`, `shadeOffersToolDecision`,
    `cronApprovalPlan`.

## Grants
- **Allow for this task.** On a Termux, ssh or shizuku shell tool, this grant covers one task.
  - It ends once nothing waits for an answer (done, stopped or failed), or after 15 idle minutes.
  - While it holds, the chat shows "Termux runs without asking until this task ends · Revoke".
  - Source: `ToolApprovalAllowList`, `ToolApprovalDefaults.TASK_SCOPED_GRANTS`.
- **Allow <host> for this task** (C1, fix rounds 1 and 2). A `termux_run_command` that matches the
  host grammar below offers this instead of the tool's grant (a hold, in the app or from his own
  Telegram chat). Until the task ends, 15 idle minutes pass or Revoke, later calls that match the
  grammar for that host run without a card; anything else asks as before.
  - **Covered, exactly** (`HostGrantGrammar`): `termux_run_command` in shell-line mode (only
    `command`, `timeout_seconds`; never executable mode, `working_dir` or `background`); one bare
    `curl` or `wget` (or its `$PREFIX/bin` path), optionally piped into ONE filter:
    `jq <literal>` (no `$`, `import`, `include`, `input`, `env`, `get_`, `modulemeta`, `debug`,
    `stderr`, `halt`, `input_filename`, `@sh`), `head -n <n>`, `tail -n <n>`,
    `grep [-i] [-E] <literal>`, `wc -l`.
    - curl: a GET or HEAD to stdout: `-s -S -f -i -I --compressed`, `-m`/`--max-time`, `-H`/`-A`
      with a literal value, `-X GET|HEAD`, `-o /dev/null`, one http(s) link. No `-L`.
    - wget: `-q`, `-O -` or `--spider`, `-T`, `--header` literal, one link (it never saves).
  - **Always asks**: ssh, and every `termux_session_start` (it is typed into his interactive
    shell, whose quoting and `!` history expansion the grammar can't follow).
  - **Never covered**: `;`, `&&`, `||`, `&`, backticks, `$(`, `$VAR`, a newline or tab, `!` or `\`
    anywhere (quotes included), a here-doc or here-string, a redirect other than `2>&1`,
    `2>/dev/null`, `>/dev/null`, an unquoted `*?[]{}~#()<`, a file argument or output, any option
    not listed, a second link or host, a non-ASCII host, `[`/`]` in the link.
  - **Runs clean**: a covered call runs without the chat's prelude (no carried exports, no
    `~/.axon/ctx` env, no carried folder) under `env -i` with only HOME, PREFIX, PATH=`$PREFIX/bin`,
    TMPDIR and LANG; the app puts `-q` first for curl (no curlrc) and `--no-config
    --max-redirect=0` for wget (no wgetrc, no redirect to another host or his LAN)
    (`hostGrantInvocation`, `HostGrantGrammar.cleanCommandLine`; the part carries `host_grant`).
  - The host must match exactly as HttpUrl writes it (lower case); a link without http(s), with
    userinfo, or an IP HttpUrl would rewrite never matches.
  - **Pauses for good**: once anything since the grant was made would pause it, it stays paused for
    the rest of its life and he holds again to re-grant. Anything: outside text other than that
    host's own covered replies (a page, another host, the screen, a notification); any other
    Termux, Shizuku, ssh or workspace shell call (any call, not parsed); any personal read
    (`readsPersonalData`, plus `transcribe_audio_file`, `take_photo`, `record_audio`,
    `list_zip_contents`, `conversation_search`, `recent_chats`). It is checked over the grant's whole
    life from the call he granted it on, his later messages and a long task's rounds included
    (`ShellRisk.hostGrantPausedSince`); a personal read earlier in the same turn also pauses it.
    It never applies in someone else's turn, an unattended run or a turn the app wrote.
  - **The task**: a turn that finishes with nothing waiting for his answer; in long-task mode,
    the whole task (`shellGrantsEndWithTurn`), like the tool grant above.
  - Source: `HostGrantGrammar`, `ToolApprovalDefaults.hostGrantCovers`, `ToolApprovalAllowList`
    (`HostGrant`, `pauseHostGrant`), `ChatToolAutoApproval.hostGrantLive`.
- **Client config files** (fix rounds 1 and 2). A write of curl's, wget's or ssh's config asks with
  a hold even under YOLO (`ShellRisk.writesClientConfig`), known by name: a last part `curlrc`,
  `.curlrc`, `wgetrc`, `.wgetrc` or `ssh_config`, or a `.ssh`, `ssh_config.d` or `etc/ssh` folder
  (`$PREFIX/etc/ssh/…`, `$PREFIX/etc/wgetrc` included); any shell call that names one and is not a
  pure read (`mv`/`ln` onto `~/.ssh`, an interpreter, a redirect); a write while the chat's shell
  stands in such a folder (`cd ~/.ssh` then `> config`); and `CURL_HOME=`, `WGETRC=` or
  `XDG_CONFIG_HOME=`.
- **Start-up files** (wave 1, B5). Every start-up file write by a Termux or workspace writer asks
  with a hold, even under YOLO, and no grant covers it (`ShellRisk.STARTUP_WRITERS`). Start-up
  files are known by pattern: any dotfile in Termux's home (`~/.x`, `$HOME/.x`, either spelling of
  the home folder: `.bash_login`, `.tmux.conf`, `.gitconfig`, `.config/fish/…`), anything under
  `$PREFIX/etc`, and the workspace's `/root/.x`, `/etc/profile(.d)` and `/etc/bash.bashrc`. A
  relative dotfile counts while the chat's shell may stand in home. Wave 3 (N1): targets are judged
  on the path they reach (`~`, `$HOME`, `$PREFIX`, `$TMPDIR` expanded, then normalised); a target
  with `..`, a glob, a variable, a backtick or a brace counts (fail closed); only a `cd X &&` inside
  the command leaves home (a failed cd, `;`, `||` or a cd in an earlier call does not); and the file
  tools refuse a real path that is a start-up file or client config when the path asked for was not
  one (`resolves_into_startup_file`). A host-grant run gets a fresh empty `HOME` under `$PREFIX/tmp`.
- **After outside text** (wave 5, controller ruling). Once a page, a message, a document or any
  other outside text reached the chat, until he taps "I trust this chat", every termux_run_command, termux_session_start,
  termux_session_send, workspace_shell, workspace_run_background and shizuku_exec call that is not
  a pure read asks, even under YOLO and past chat grants, and so does every termux_write_file and
  termux_edit_file (`YoloTripwire`, `ShellRisk.isPureRead`: a strict allowlist of read-only
  commands such as `ls`, `cat`, `grep`, `head`, `git status`/`log`/`diff`/`show`, with no output
  but the screen or /dev/null and no `$(…)` or backtick; interpreters never qualify). Wave 7: a
  command is read by its first word as typed, so an assignment (`GIT_CONFIG_COUNT=1 git status`),
  a wrapper (`env`, `command`, `nice`, `timeout`, `xargs`, …) or a path (`./ls`) in front makes it
  ask; `less` and `more` are off the list; `printf -v`, `test -v` and git's `--output`,
  `--ext-diff` and `--textconv` ask; only a plain `$NAME`/`${NAME}` expansion passes (no other
  `${…}`, `$[…]` or `((…))`); a termux_session_send always asks. Accepted friction: `find`, `rg`,
  `jq`, `sed -n` and `awk` ask after a page. With no outside text only literal start-up targets
  ask (an unknowable target like `*.sh` or `"$OUT"` no longer does), but a start-up or client-config
  name in an unknowable target still holds (`../.bashrc`, `"$D/.bashrc"`, `~+/.profile`,
  `~/.b*_login`). Residual: with no outside text, an oddly spelled start-up write the model makes
  on its own runs under YOLO; the threat needs injected text, and injected text triggers the rule.
  Known limits: outside text counts per turn; a hostile `.git/config` already on disk can run a
  program from `git status`/`diff` (getting one there needs a clone, which asks after outside
  text). A call's exports of HOME, PREFIX, TMPDIR, BASH_ENV, ENV, LD_PRELOAD, LD_LIBRARY_PATH,
  PROMPT_COMMAND, GIT_SSH_COMMAND, NODE_OPTIONS and PYTHONSTARTUP, and (wave 7) LESSOPEN, LESSCLOSE,
  PAGER, GIT_PAGER, GIT_EXTERNAL_DIFF, any GIT_CONFIG_*, CDPATH, PYTHONPATH, PERL5OPT, PERL5LIB and
  RUBYOPT, don't carry into the next call.
- **When he is away** (wave 1, B1). In a turn he is not present for (one the app wrote: the
  standup, Termux Continue, a sub-agent's report), every Termux shell and ssh call parks with a card
  he approves from the notification or Telegram, whatever YOLO or a grant says
  (`shellParksWhenAway`); `shizuku_exec` is refused not_present there. Any phone shell call counts
  as a personal read for later links, and a shell that captures sound, a photo or the screen
  (`termux-microphone-record`, `termux-camera-photo`, `termux-speech-to-text`, `screencap`,
  `screenrecord`, `am start` with a capture action) is flagged `capture` and asks after outside text.
- **Shell output as outside text** (wave 1, B3). ssh output always counts; a phone or workspace
  command's counts when it reached the network, ran a `termux-*` command, `content`, `dumpsys`,
  `logcat` or `cmd`, or named his storage, `/download` or `/upload` (`ShellRisk.outsideCommand`).
- **Where a file really is** (wave 1, B4). `termux_read_file`, `termux_edit_file` and
  `termux_write_file` decide on the resolved path: one that was not his storage by name but
  resolves into it is refused with `resolves_into_shared_storage`.
- **Auto-approve (YOLO).** It still covers Termux, by the owner's choice. Its switch is in the
  composer's + sheet ("Auto-approve tools", with its on/off line); the chat itself shows no bar
  for it (removed at the owner's request). Hardline blocks still apply.

## Floors that no approval overrides
- **Hardline guard** (`HardlineCommandGuard`). It refuses these whatever is approved:
  - deletes of `/`, home, a system folder (`/etc`, `/usr`, `/var`, `/bin`, `/sbin`, `/boot`, `/lib`)
    itself or everything in it, shared storage, Termux's own `files/home`, `files/usr` and
    `$PREFIX`, and the `~/storage/*` links;
  - inside a system folder, a recursive delete or a target the shell expands (`*`, `?`, `[`, `{`,
    `$` or a backtick). Three chores are not refused (the owner's decision, 2026-12-06) and get the
    normal approval like any other command: a plain non-recursive `rm` of named files there
    (`rm /var/log/old.log`), `docker run --rm` (its `--rm` deletes nothing), and `kill -1 <pid>` (a
    SIGHUP to that one process);
  - `kill` with `-1` as the target, which signals every process (`kill -9 -1`, `kill -s KILL -1`,
    a bare `kill -1`);
  - decoded payloads piped into any shell or interpreter, and `eval $(…)` or `` eval `…` ``.

  It reads each command both as written and with quotes and backslashes removed. The target may
  come after other arguments. Plain `curl … | sh` is left to the approval card.
- **Screen tools** (and `keyboard_press_key`'s Enter) refuse to type, tap or press Enter while Termux is focused. Back, home, recents
  and scrolling still work. Source: `TermuxScreenGuard`.
- **`termux_read_file`.**
  - It reads inside Termux home without asking, and asks anywhere else, including `~/storage`. A
    home path whose link leads out is refused.
  - It refuses key and token files, among them `.ssh`, `.env`, `*.pem`, Claude's
    `.credentials.json`, the Hugging Face token, Codex `auth.json` and gcloud.
  - Secret-named exports in shell start-up files read back as `[secret masked]`, and write or
    edit refuse content that carries the mask.

## Running a command (`termux_run_command`)
- **Wrapper.** Every Termux call runs under `TermuxRuns.wrapperScript`:
  - stdin is `/dev/null`, so a prompt gets end-of-input and fails fast instead of hanging until
    the timeout;
  - the command runs in its own process group, recorded in `~/.axon/runs/<id>/pgid`;
  - the run folder is removed when the command ends.
- **Stop** ends the whole process group, children included (`TermuxRuns.killScript`). An internal
  call is killed at its timeout. A user's command that is still at work when the capture gives up
  keeps running as a job `exec_job_stop` can end. `pkg install` is never cut mid-dpkg.
- **A job left running says when it ends.** Every recorded run carries a finish token. On a
  timeout the run is marked `detached` (RUN_COMMAND: one `touch`; bridge: DETACH), and its end
  then sends the same signal background runs send: the notification with Continue, and the
  record settled. The timeout result points at `exec_job_read` and, on the bridge, carries
  `output_so_far`.
- **One terminal per chat** (`TermuxChatShell`, bash builtins only after the first call: each
  extra program cost tens of milliseconds a call on the phone). A command-mode call restores the folder its
  chat's last call ended in and what it exported, from `~/.axon/ctx/<hash>/{cwd,env}`, and saves
  them in an EXIT trap, so `exit 3` still saves and keeps its status. A `working_dir` the call
  names wins. Background runs and incognito chats start fresh and save nothing. A run left
  running past its timeout (marked `detached`) does not save when it ends. Folders idle for 14
  days are cleared, and deleting a chat clears its own.
- **Job records.** A run is recorded RUNNING before it is dispatched, with `run:<id>` as its
  handle, then settled. A detached run's finish broadcast fires after the child exits, so an early
  `exit` or `set -e` in the command cannot skip it.
- **Output.**
  - A recorded run (not incognito) keeps its whole output in Termux, in
    `~/.axon/runs/<id>/{out,err}` (`TermuxRuns.keptWrapperScript`). The wrapper itself sends back
    the start (a quarter of the budget) and the end, under Termux's 100K cut, with the full sizes
    (`stdout_bytes`). `exec_job_read` pages the whole file; `stream="stderr"` reads the errors.
  - An incognito run keeps nothing. Its output is cut here the same way; what Termux dropped is
    reported as `termux_dropped_chars`.
  - `duration_ms` is returned.
- **Stuck records are settled** (`TermuxReconciler`). A finish broadcast can be lost (Axon or
  Termux killed, a reboot). At app start, on `exec_jobs_list` and when the Sessions page opens,
  one read-only probe reads each run folder's `exit` file and process group and lists the tmux
  sessions. RUNNING records become DONE, FAILED or ORPHANED; a record younger than a minute is
  left alone. The same call clears run folders older than 7 days (live ones are kept), logs older
  than 14 days and transcription temp files older than a day. Nothing runs when no Termux record
  is RUNNING.
- **Wake lock.** A background run calls `termux-wake-lock` while it works, so Android does not
  freeze Termux with the screen off, and marks its run folder as a holder (`wake`). The lock is
  released when the last live holder is gone: at the run's own end, by `exec_job_stop`/Stop
  (`killScript`), or by the reconciler's cleanup for a holder Android killed. A lock the user took
  in Termux is never released by Axon. "Alive" checks the group's leader start time too, so a
  reused process id does not count (`TermuxRuns.ALIVE_FN`).
- **Settled records stay settled.** The reconciler only settles a record that is still RUNNING
  when it writes, so a Stop between the probe and the write wins.
- **Kept output is robust:** stdout and stderr are split by a per-run line, so output cannot fake
  it; a character cut by the byte cut is dropped, not shown broken; the wrapper's own stderr is
  silenced so a signal's "Killed" line cannot make Termux halve stdout; budgets stay under 90K.
- **Errors name their real cause:**
  - `termux_external_apps_off`: Termux's own refusal text;
  - `termux_permission_denied`;
  - `timeout`: Termux did not answer, so open it and set battery to Unrestricted;
  - `termux_background_start_blocked`: Android refused to start Termux in the background.

  A smoke test that gets no answer reports "Termux did not answer". It no longer blames
  allow-external-apps.

## Sessions and logs
- **Owned by a chat** (`TermuxSessionOwners`). A session belongs to the conversation that opened
  it (its job record; incognito sessions are remembered in memory). Send, read, kill and list
  from any other chat answer `session_not_found`, so a page read in chat B cannot type into an
  ssh login opened in chat A. The tools only touch Axon's own `rk_` sessions, by exact name: tmux
  matches `-t` by prefix, pattern and `name:window`, so a name with no owner on record (`rk_ssh`,
  an incognito session from before a restart) is refused rather than left to tmux. Deleting a chat
  (or its assistant) ends its sessions. A caller with no conversation (direct cron, workflows) is
  not judged.
- **No fire-and-forget run.** `termux_run_command` lost `interactive=true`, which opened a visible
  Termux window, captured nothing and could not be stopped; `termux_session_start` covers it.
- **Gone sessions.** tmux reports a missing session as exit 1 with "can't find session". Send,
  read and poll now treat that as `session_not_found` instead of an empty, live screen
  (`sessionGone`).
- **Unknown exits.** A wait that times out reports its exit code as unknown, not 0.
- **Idle reaper.** A session reaped after 6 idle hours finishes its job record.
- **Log reads** (`termux_session_read`, `exec_job_read`):
  - they report `total_lines`;
  - `from_line` of 0 or less reads the last `max_lines` lines;
  - a page is capped at 48 KB;
  - a session log read also says `session_alive`.
- **Log trim.** The log is trimmed in place, so the `pipe-pane` writer keeps appending to it.

## Files (`termux_read_file`, `termux_write_file`, `termux_edit_file`, skill import/export)
- **Moved in checked pieces.**
  - A whole-file result used to come back cut from the front past about 75 KB, so a skill import
    could decode it into garbage and install it.
  - Reads now go in 36 KB pieces, which Termux returns whole, and are checked against a sha256
    taken first.
  - Writes go in 72 KB pieces into a temp file beside the real target. Termux checks their sha256
    before moving it into place.
  - Writes take up to 1 MB per call; edits up to 512 KB.
- **Writes keep the file.** A write goes to where the path really leads, so a symlinked dotfile
  is written through rather than replaced. It keeps the target's mode, so an edited script stays
  executable. A key-store target is refused, and a directory is refused.
- **Paging stops at whole lines.** A single line longer than a page is cut and flagged
  `line_truncated`. The line count includes a last line that has no newline.
- **Transcription.**
  - A recording in Axon's own storage is copied into `~/.axon/tmp` first (up to 10 MB), because
    ffmpeg runs as Termux and could not read it.
  - A file in Termux's home is used where it is.
  - Each call converts to its own WAV, and the temp files are removed afterwards.
  - If Termux cannot read shared storage, the advice is `termux-setup-storage`.

## Setup and what the model is told
- **Setup in 4 steps:**
  1. Install Termux from F-Droid or GitHub (not Google Play).
  2. Turn Termux on in Assistant → Local tools and allow the permission.
  3. Paste one command in Termux: `mkdir -p ~/.termux && echo 'allow-external-apps=true' >> ~/.termux/termux.properties && termux-reload-settings`.
  4. Come back: the row and Settings → Termux check themselves.

  No force-stop is needed any more. Settings → Termux copies the command with one tap.
- **Doctor** (when a Termux tool is on) checks the chain in order and stops at the first break:
  1. Termux installed → link to F-Droid.
  2. Termux build: the Google Play build (`googleplay.` version name) or a Termux with no
     `RunCommandService` fails, with the F-Droid link.
  3. Run commands permission → Settings → Termux.
  4. Termux answers: a real round trip (`TermuxDoctor.SMOKE_SCRIPT`). It shows the version and
     source (`$TERMUX_VERSION`, `$TERMUX_APK_RELEASE`) and names any missing command Axon calls
     (tmux, am, base64, sha256sum, awk, find, termux-wake-lock), with one `pkg install` line to
     copy. allow-external-apps off and no answer get their own text and fix. A pass marks Termux
     verified.
  5. Battery: Termux not Unrestricted → Termux app info.
  6. Child-process limit (Android 12+): read through Shizuku when it is ready. When on, Shizuku
     can turn it off (Android 12L+); without Shizuku the row points to Developer options.

  The setup page's missing-command check uses the same list.
- **The bundled agent-core `TOOLS.md`** says:
  - which tool to use when, for every Termux and `exec_job*` tool;
  - that within a chat `cd` and `export` carry over (one terminal), with stdin closed;
  - which `~` each tool family means;
  - that F-Droid or GitHub are the install sources;
  - to bind servers to `127.0.0.1`.

  `HEARTBEAT.md`, `SOUL.md` and the autonomous-agent skill match. These assets reach the phone on
  the next app start, because they are re-seeded by hash.

## Risk review (Step 2)
- **Flags.** `ShellRisk` reads each shell call, split at `; | & && ||` and newlines outside
  quotes, and also reads what runs inside `$(…)`, `<(…)`, backticks and `sh -c "…"`. A session
  send is read together with the text already typed on that line. It flags:
  - network use (curl, wget, nc, scp, rsync, ssh, gh, `git clone/pull/fetch/push`, `/dev/tcp`);
  - running what is piped in or downloaded (`| sh`, `bash <(curl …)`);
  - decode or eval;
  - deletes;
  - writes to start-up or Termux settings files;
  - key or token paths;
  - running a file the agent wrote in this chat;
  - recording sound, taking a photo or capturing the screen (`capture`);
  - sending a text message or placing a phone call (`sms_or_call`: `termux-sms-send`,
    `termux-telephony-call`, or the termux-api binary asked for `SmsSend` or `TelephonyCall`).

  `termux-open-url` counts as network use. Installing software (`pkg`, `pip` or `npm install`) is
  not flagged: with auto-approve on nothing would run differently, and with it off every install in
  a setup task would need its own hold.
- **Outside text.** A call is also marked while the chat holds outside text he has not cleared
  with "I trust this chat": a web page, a notification, a message, MCP, a file or screen read, a
  listing of his shared storage, a document or photo he sent, the provider's own web search, or
  the screen context the owner sent, in any message of the chat (`ShellRisk.untrustedSourceInChat`).
  Shell output counts when its command reached the network, or when it reads a job or a session
  whose command did (`exec_job_read` of a `git clone`, an `ssh` session's screen); a job with no
  record counts.
- **What a flagged or marked call gets:**
  - It is never covered by an "Allow for this task" grant; only a call flagged for network
    use alone that matches the host grammar can ride "Allow <host> for this task" (see Grants).
  - The loop stamps the review on the pending part (`metadata.approval_review`).
  - The card names the flags and the source in red.
  - A flagged call needs a one-second hold to allow, and offers no grant button except the
    host grant above (a hold too).
  - One-line surfaces never approve a flagged call.
- **Key masking.** Before it is stored, backed up or relayed, shell output and `termux_read_file`
  text have their private keys, JWTs and API tokens (`sk-`, `ghp_`, `github_pat_`, `hf_`, `AKIA`,
  `AIza`, `xox*`) replaced by their kind plus `[secret masked]`.

## Undo (Step 3)
- **Files** (`TermuxUndo`). `termux_write_file` and `termux_edit_file` keep the file as it was,
  or the fact that there was none, in Axon's storage (`filesDir/termux-undo`). The limits are
  512 KB per file, 30 changes and 16 MB in all; the oldest go first.
- **rm.** An `rm` of plain paths (absolute or `~/...`, no patterns, variables or relative paths)
  is archived in Termux before it runs, if the paths total 4 MB or less
  (`~/.axon/undo/<id>.tgz`, cleared after 7 days).
- **The button.** The result carries `undo_id`, and the card shows **Undo**. It is the owner's own
  action, not a model tool, so no approval is asked.
- **What Undo refuses.** A file is put back only while its SHA-256 is still what the agent wrote.
  `rm` is undone only while nothing stands at those paths again. A file the agent created is
  removed.
- **Incognito** chats keep nothing.

## Intent check (Step 3)
- **What.** When a turn stops for a shell call's approval (outside incognito), the fast model gets
  two things: the owner's last typed message, without the screen context the app appends, and the
  command, without comment lines. It answers `MATCH: yes|no|unclear` and `WHAT:`, a sentence
  under 20 words (`TermuxIntentCheck`; 200 tokens, 10 s, once per call).
- **What it never sees.** It reads no page, file or tool text, so text injected there cannot talk
  it round.
- **Its own guards.** Trailing comments are removed too, and the quotes cannot be closed from
  inside. A command that carries the answer's own words (`MATCH:`) never earns a plain "yes".
  Chats with no owner at the keyboard (cron, sub-agents, workflows) are not checked.
- **The card.** It shows "Checked: <what>". A "no" shows "Does not match what you asked: <what>"
  in red and makes Allow a one-second hold.
- **Advisory.** No fast model, a failure or a timeout shows nothing and blocks nothing.

## Session waits (Step 2)
- **Prompt hook.** A session's shell is `bash --rcfile ~/.axon/session-v1.rc -i`. That file
  reads what a login shell reads (Termux's `etc/profile`, then the first of `~/.bash_profile`,
  `~/.bash_login`, `~/.profile`), as sessions did before, then a prompt hook. A user who chose
  zsh or fish in `~/.termux/shell` gets that shell as a login shell, without exit codes. Each time the prompt returns, the hook
  bumps the pane option `@axon_seq` and stores the finished command's exit status in `@axon_ec`.
- **Exit codes.** Before input is sent, the batched send reads `@axon_seq`. A typed command
  therefore reports `exited` and its exit code once the prompt comes back. Before this, only the
  shell itself exiting ended a wait.
- **One wait in Termux.** A wait (`wait_for`, `wait_for_exit`, settle) is one script that loops
  inside Termux every 0.25 s and answers once (`TermuxSessionWait.SCRIPT`). It used to be a
  RUN_COMMAND round trip from the app every 200 ms. `wait_for` is matched against the whole
  screen with `grep -zE`, like the app's regex was: `$` is the end of the screen, a leading `(?i)`
  ignores case, `\d` works, and a pattern that is not a valid regex is matched as plain text.
- **Older sessions.** A session started before this change has no hook. Its waits settle or time
  out as before.

## Recipes: schedules, waking Axon, tunnels (C2)

The bundled skill `termux-recipes` (`assets/default-skills/termux-recipes/SKILL.md`) teaches these;
every install, write and schedule step still asks.
- **Termux cron.** `pkg install cronie termux-services`, a new shell so the service daemon starts,
  then `sv-enable crond` (termux-services README; cronie's service is `crond`, termux-packages
  `packages/cronie/build.sh`). A crontab change is a flagged start-up write (hold).
  - **Reboots.** Termux:Boot (same install source as Termux; opened once) runs
    `~/.termux/boot/*` in sorted order. The skill's `start-services` is the README's example with
    `.` for `source`: `termux-wake-lock`, then `. $PREFIX/etc/profile.d/start-services.sh`.
  - **Results.** After `termux-setup-storage` the script writes to `~/storage/shared/Axon/…`; Axon
    reads it with `read_file` (`/sdcard/Axon/…`), a personal read like any shared-storage file.
  - **No cron.** `termux-job-scheduler --script … --period-ms … --persisted true` (Termux:API);
    15 minutes is the shortest period since Android 7 (its own usage text).
- **Waking a job.** `external_automation_status` returns `run_job_broadcast`, the exact line for
  this build: `am broadcast --user 0 -n <package>/<ExternalAutomationReceiver> -a <RUN_JOB>
  --es job_id <JOB_ID> --es token "$(cat ~/.config/axon/token.key)"` (the same `am broadcast --user
  0 -n …` form `ExecDoneReceiver.broadcastLine` already runs from Termux; `-n` takes the full class
  name because the package, `excp.rikkahub`, differs from the class's). He saves the token in that
  file himself: `termux_read_file` refuses `*.key` and a command naming it is flagged, so it never
  enters a chat. RUN_JOB fires the job with its pins and is refused while automations are paused.
- **SSH tunnel.** `termux_session_start "ssh -N -L 8080:localhost:80 user@host"`, then curl
  `localhost:8080` from Termux (`web_fetch` never reaches localhost); `termux_session_kill` closes
  it. A session always asks, so the tunnel asks once per session; curling through it from Termux
  asks too (localhost is another host, see Grants).
