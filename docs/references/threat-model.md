# Threat model

**Audit reference:** 2026-10-18 P2.5.1. RikkaHub is a **sideloaded, local-first** Android
agent app. This document states what it defends against, what it deliberately does not, and
where the trust boundaries sit. It is the contract the permission surface
(`docs/references/distribution-and-permissions.md`) and the tool policy
(`docs/references/tool-surface.md`) implement.

## Assets

| Asset | Where it lives | Why it matters |
|---|---|---|
| Provider API keys, OAuth tokens | `AppKeystoreAliases` registry + encrypted prefs | Spend/impersonation; never logged (secret redaction) |
| Conversations, memories, attachments | Room DB, chat files, workspaces | Private content; backup/snapshot exposure |
| Device control capability | Tools: shell, files, accessibility (taps, typing, Enter), SMS, calls, screen capture | An injected instruction could act as the user |
| Local web server (`:web`) | LAN listener with token auth | Same data from another device on the network |
| The device's other apps | Accessibility, notification listener, all-files access | Broad read surface if the agent is manipulated |

## Adversaries

1. **Hostile web content** — a page, search result, or model response that embeds
   instructions ("ignore previous…"). Defended by treating tool/search content as untrusted
   data, stripping links/media, and never executing page text as instructions.
2. **A malicious app on the same device** — cannot drive exported entry points without the
   trusted-caller rule (HOME app or self), cannot read the encrypted stores, and cannot call
   the agent's tools directly through the app.
3. **A LAN peer** — the web server requires bearer-token auth and answers only to IP-literal, `localhost` and `.local` Host names (a DNS-rebinding page arrives under its own domain and gets 421); no unauthenticated
   state exists and provisioning runs before every bind.
4. **A hostile MCP/API server** — tool results are untrusted; headless runs reject
   loopback/metadata/private-LAN URL literals; per-server `readOnly` is a user declaration,
   not a guess; hardline tools still prompt.
5. **The LLM itself (misalignment/drift)** — default-deny tool policy, per-call approval for
   side effects, unattended-run restrictions, budget caps, the `NO_ALWAYS_ALLOW` set, and
   chat-scoped-only grants for shell tools (`CHAT_SCOPE_ONLY`).

## Trust boundaries

| Boundary | Rule |
|---|---|
| App → OS | Least-privilege permissions; dangerous grants are opt-in per feature, never requested at startup. |
| Agent → tools | Every tool has a policy class; side effects require approval unless reviewed; MCP is `mcp__` opaque and fails closed. **Other people get a safe list only** (his decision, 2026-12-03): a turn someone other than the owner started (`isOthersTurn`: a conversation bound to any Telegram chat that is not his own private chat with the bot, so another person's chat, every group and a room bridged to one, app-written and sub-agent turns in it included; with no owner chat set, every Telegram chat) may only chat, search the web, read public pages, check the weather and draw charts: `OTHERS_SAFE_TOOLS` is `search_web`, `web_fetch`, `web_extract`, `get_weather`, `render_chart`, `get_time_info`, `update_plan`, `tool_search` and `room_pass` (a room member staying quiet; it reads and changes nothing). Default deny: nothing else is offered (tool_search finds nothing else, the fast-path router stays out), and a call to anything else, a tool added later included, fails at once with `not_present` ("Only the owner can use this. Here I can chat, search the web and check the weather."), with no card, no park, no YOLO, chat-grant or Always bypass, on a resume and on Re-run too. There `web_fetch`/`web_extract` only GET or HEAD public hosts with no `{{key:…}}` and no rendered page, `render_chart` never saves (`save_png`), the provider's image generation is off, his memories, recent chats, continuity note, intentions, workspace notes and phone placeholders stay out of the prompt, no photo goes to his OCR model, nothing said there is extracted into his memories or commitments, and the prompt says someone else is talking. A Telegram Allow from any chat but his own is refused for every tool; a Deny works anywhere. The bot's own commands and buttons are his alone too, except `/start`, `/help`, `/new`, `/stop` (only that chat's own turn) and approval cards; their files go to app cache, never his shared storage. Who counts as him (Default chat, whitelist, token) changes only with a card every time, YOLO or not, and his notifications go only to his own chat. His own turns (the app, his own bot chat, the app's own turns in his conversations, his jobs, workflows and sub-agents) keep the rest of this row: in a turn he is not present for every call `requiresPresence` names, decided on the name and the arguments, fails with `not_present` the same way. It covers email, SMS, notifications, contacts and call log; his screen, a field, a decrypted secret, his location and his calendar; a clipboard read; a search or list of his other chats; creating, changing, starting, pausing or deleting a scheduled job or a workflow; editing his calendar; and a file in his shared storage read, listed, found or described, decided on the path the tool opens (`/sdcard`, `/storage/`, `content://` and their aliases, `/proc/self/root`, `..`, Termux's `~/storage`). It does not cover a workspace file or a shell command that reads the same data, except the workspace's read-only `/download` (C3, off unless he turns it on per workspace): `workspace_read_file`/`workspace_read_folder` under it, and while any workspace has it on every `workspace_shell`/`workspace_run_background`, count as personal reads. `/download` is a fresh read-only copy per command (PRoot has no read-only bind), so nothing in a workspace can change his Download folder; a job's read pin is checked first, and his own automation's unattended run (a job, `RUN_JOB`, `RUN_TASK`, a Forge draft or a skill test; never a sub-agent child or a workflow) keeps the unattended tier for the reads no pin covers (the brief's calendar). See `security-hardening.md`, "Present" and "Other people". |
| App → network | All egress through the shared guarded client; private/LAN/metadata targets are refused for unattended runs; no silent update channel. In a run he is present for (the app, or his own private Telegram chat with the bot; never a group, another whitelisted person, a job or a turn the app started) `web_fetch`, `download_file` and the Telegram browser may reach only the hosts he listed in My servers, never loopback or link-local; a chain that starts on, or passes through, an unlisted host can't reach them, and the browser checks every load against the page on top. `web_fetch` writes (POST, PUT, PATCH, DELETE) and its keys run only then too, and a key goes over plain http only straight to a listed server's private address. See `security-hardening.md`, "My servers". |
| App → his IMAP server (email) | One account he saves in Settings › Email. TLS from the first byte (993) or STARTTLS required, the certificate must name the host, TLS on 143 refused; read-only: the folder is opened with EXAMINE and bodies are fetched with BODY.PEEK, so nothing is marked read, moved or deleted, and only a message's text part is downloaded. The app password is sealed with the Keystore key `axon_email_v1`, bound to host, port, security and user, never a tool argument, result or log line, and never re-sent to a changed server without being typed again; it travels only in a credentials backup. Mail is outside text (provenance `email`). Read only in a turn he is present for, or by a job's Email read pin in a sealed run (`not_present` everywhere else). See `security-hardening.md`, "Email over IMAP". |
| Web client → app | Token-authenticated sessions, redacted settings snapshot, no filesystem paths beyond routed endpoints. |
| App → Termux helper (fast bridge, opt-in) | 127.0.0.1 only; a fresh 32-byte token per Axon process, passed on stdin, never argv or disk; mutual HMAC proof before any command, so neither another app on the port nor a stale helper is trusted; one unauthenticated connection at a time. Approvals happen in Axon before a command reaches either path. See `termux-bridge.md`. |
| Scheduled job → away runs (pinned approvals) | A job he created may, while he is away, use only what runs unattended plus what he **pinned** on it: one exact call (`web_fetch` GET with no body, `termux_run_command`) he approved once, or a personal-data read (notifications, SMS, email, contacts, call log). Pins are made only on the job's page after his fingerprint or device PIN; no tool can reach the pin store. Each pin is HMAC-SHA256-signed with the Keystore key `axon_pin_mac_v1` over owner, kind, tool, canonical arguments and the job's content hash, so a restored, planted or edited row fails its MAC and is deleted, and any edit to what the job does or when it runs (prompt, mode, actions, ask policy, delivery, assistant, schedule, caps, whether it is the daily brief) voids every pin. A run with any pin is **sealed** (a read pin reads notifications, SMS or mail, and an exact pin, a keyed fetch or a Termux command, can read private data too; all of it is outside text), so it may run only local reads (READ_ONLY), the reviewed unattended keeps (not `research_digest` or `show_location_on_map`), `tool_search`, `get_weather`, its pinned reads and its exact pins; `search_web`, every other fetch and every send is refused, the model's built-in provider tools are stripped from the run's requests, its compaction summary and its chat title, and a refused call fails instead of parking for approval. Its answer reaches Telegram only through the app's own delivery to his owner chat (plain text, previews off, 30 a day); `telegram_send_message` stays refused unattended. Tasker's `RUN_JOB` fires a job by id with its pins; a free-text `RUN_TASK` never gets pins. See `security-hardening.md`, "Pinned approvals". |
| Backup → disk/cloud | The manual export can be encrypted (AES-256-GCM, PBKDF2-SHA256 at 600k iterations, v3); WebDAV/S3 sync uploads the archive (chats, memories, settings) **unencrypted** and refuses the credentials item, and its settings page says so; secrets excluded or re-encrypted; incognito conversations, their attachments and tool outputs are stripped; restore validates before opening, never restores the external-automation trust list, and does not give live secrets to an endpoint the archive changed. After each daily safe backup the same encrypted, verified file (keys included) leaves the phone: to WebDAV and S3 when set up (older copies there rotate only after the new one is listed at full size, never on a shrunk run), then to his own Telegram chat only (`TelegramBotConfig.ownerChatId` with the bot usable, never a group or a second whitelisted person). A file the cipher does not recognise as encrypted is never sent. Over Telegram's 50 MB a smaller copy is made through the same cipher (database without its keyword index and meaning-search vectors, settings, keys, skills, the agent's notes, the journal; no uploads, pictures, videos, tool outputs, fonts or workspaces), and nothing goes when even that is too big. The nightly copy leaves only on a network without data limits; "Back up now" on any. Each copy is only as strong as the passphrase (8 characters minimum), and Telegram copies are never rotated. Pinned approvals and the automation trust list stay out of every archive, these included. Restore is the same Import, file, passphrase path. |

## What is NOT defended

- **A fully compromised device or OS** (root, malicious accessibility service, ADB with
  debug keys): no local-only app can win this fight.
- **A user who deliberately grants every dangerous permission** and approves every tool call:
  the app shows consequences; it cannot prevent a consenting owner from acting.
- **Provider compromise** (the remote API returns malicious content): results are treated as
  untrusted input, but the app cannot verify the provider's honesty.
- **Network observation by the OS/VPN**: TLS is delegated to the platform trust store; the
  app does not pin certificates.
- **A planted cloud archive's prompts, memories and workflow grants** (known limit): a restore
  from WebDAV/S3 (an untrusted archive, `untrustedArchiveDrops` in `BackupManager.kt`) drops
  secrets, the secret-gated stores, skills and agent-home files, but still installs
  `settings.json` (the assistants' system prompts) and the database (memories, which go into
  every prompt, and workflow rows with their recorded grants, such as for `launch_app`,
  `click_node` and `set_text`). Whoever can write to that sync folder can leave a lasting
  prompt injection or a pre-approved workflow through it, the same class the skills drop
  closes. Treat the sync folder as trusted as the phone itself; dropping or quarantining
  prompts and workflow grants from an untrusted archive is the owner's decision, not made yet.
  **Closed for pinned approvals:** no archive carries `pinned_grants` (a code-only strip list,
  `DatabaseBackup.PIN_TABLES`, on every archive including the local pre-restore copy), a staged
  restore's database is wiped of pins, and any applied restore leaves a marker that wipes every
  pin on the next read. A planted row would fail its MAC anyway (the key never leaves the phone);
  the wipe also covers a same-phone restore, where the key survives.
- **Play Store policy compliance**: distribution is sideload-only and documented; the Play
  posture is in `distribution-and-permissions.md`.
- **The proot workspace as a boundary**: workspace commands run as the app's own Linux user, with
  the host `/proc` visible and the app's skills, uploads and tool outputs mounted in. The workspace
  keeps the agent's scratch projects tidy; it does not contain a hostile command. Its commands get
  the same review as Termux and SSH commands (`ShellRisk`): with YOLO off, a flagged command, or
  one proposed while the chat holds outside text he has not cleared ("I trust this chat"), asks
  even when the workspace is set to run commands unasked. With YOLO on, only the tripwire asks
  (`YoloTripwire`): while that outside text stands, for the high-risk commands listed in
  `security-hardening.md` section 1. The web remote has no clear button and never runs
  auto-approved, so there every workspace command asks while the chat holds such text.

## Verification anchors

- `ToolPolicyMetadataTest` / `ToolPolicyMatrix` — every tool classified, default deny.
- `PlatformHardeningTest`, `McpUrlGuardHeadlessTest` — exported entries, WebView, FLAG_SECURE,
  unattended MCP restrictions.
- `WebAuthGateTest`, `WebAuthProvisioningTest`, `WebApiHardeningTest` — the LAN server.
- `BackupCipherTest`, `BackupSecretsTest` — encrypted backups.
- `PinnedGrantPolicyTest`, `PinnedRunPolicyTest`, `TelegramOwnerDeliveryTest`,
  `PinnedApprovalsVMTest`, `ExternalJobRunnerTest` — pinned approvals, sealed runs, the app's
  Telegram delivery, the restore wipe.
- `docs/references/local-hardening-notes.md` — the reasoning log for the security rounds.
