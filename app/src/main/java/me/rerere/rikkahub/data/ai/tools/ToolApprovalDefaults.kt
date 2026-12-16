package me.rerere.rikkahub.data.ai.tools

/**
 * The approval policy's name lists and the predicates that read them.
 *
 * Whether a call asks ([requiresApproval]) starts from the tool's policy class in
 * [TOOL_POLICY_CLASSES] (ToolPolicyMetadata.kt): READ_ONLY and REMOTE_READ run without a card,
 * every other class asks, and a name with no class asks (fails closed). [ALWAYS_ASK] and
 * [NO_ALWAYS_ALLOW] make a tool ask whatever its class, and the reviewed [INTERACTIVE_AUTO_APPROVE]
 * names run without one. Privacy-sensitive READS (contacts, SMS, call log, mail, notifications)
 * are read classes yet sit in ALWAYS_ASK: reading them into the model's context deserves the same
 * friction as a write, the data leaves the device either way. An `mcp__` name asks here, and keeps
 * asking unless its server is declared read-only (McpApprovalPolicy, applied where MCP tools are
 * built).
 *
 * Some answers read the arguments, not only the name: a tool's own needsApproval (termux_read_file
 * outside Termux home, [ARGUMENT_SCOPED]), the shell review ([ShellRisk]), a web_fetch write that no
 * chat grant covers ([chatGrantCovers]), a call proposed after outside text ([asksAfterOutsideText]).
 *
 * A call that asks may still run without a card under YOLO, "Allow in this chat" or "Always Allow"
 * (shouldAutoApproveTool); which of those may cover a tool is decided by the lists here
 * ([ASK_EVEN_IN_YOLO], [CHAT_SCOPE_ONLY], [TASK_SCOPED_GRANTS], [NO_CHAT_GRANT], [allowsAlwaysAllow]).
 * A run with no one to ask (a job, a workflow, a sub-agent) uses [allowedUnattended] or one of
 * its variants ([allowedInDirectJob], [allowedInWorkflowAction], [allowedInSealedRun]) instead.
 *
 * A new LLM-callable tool needs a row in [TOOL_POLICY_CLASSES]. Then decide whether a grant for it
 * may be remembered ([NO_ALWAYS_ALLOW], [CHAT_SCOPE_ONLY]), whether it may run unattended
 * ([UNATTENDED_FORBIDDEN], [UNATTENDED_ALLOWED_KEEPS]), and whether it belongs to a family in
 * [TOOL_FAMILIES], whose members must share these rules.
 */
object ToolApprovalDefaults {

    /** Tool names that ALWAYS require approval unless the user has granted an exception. */
    val ALWAYS_ASK: Set<String> = setOf(
        // Precise location is personal data (see DEVICE_AND_PII_CHAT_SCOPE): it asks every time.
        "get_location",
        // Shell / arbitrary code execution
        "termux_run_command",
        "termux_write_file",
        "termux_edit_file",
        "termux_session_start",  // opens a persistent interactive shell; the meaningful consent moment
        // Persistent-pty input: once a session exists, every send is model-authored shell
        // input. The start-approval covers opening the session, not the stream of commands
        // that follow — without this entry the model gets unlimited unapproved pty access.
        "termux_session_send",
        "transcribe_audio_file",  // shells out to whisper-cli via Termux; reads arbitrary audio files
        "eval_javascript",

        // Shell via Shizuku (shell UID, no root)
        "shizuku_exec",

        // Remote shell (SSH)
        "ssh_exec",
        "ssh_exec_saved",
        "ssh_upload",
        "ssh_download",
        "ssh_forget_host_key",
        "save_ssh_host",
        "delete_ssh_host",

        // The in-app browser is a real browser with the user's network
        // position: opening a model-chosen URL is the consent moment (router admin pages,
        // LAN devices and the app's own web server are all reachable). The headless render
        // session already refuses private targets per request; the foreground browser can
        // reach them by design, so the destination is approved once per task.
        "browser_open",

        // Filesystem / network writes
        "write_text_file",
        "download_file",
        "scan_media",

        // Cron mutations (read is free; mutate asks)
        "schedule_job",
        // edit_job can rewrite a job's prompt/actions/cadence and re-arm it;
        // it was missing here and from UNATTENDED_FORBIDDEN while every sibling was present.
        "edit_job",
        "delete_job",
        "pause_job",
        "resume_job",
        "trigger_job_now",
        "get_job_history",

        // UI manipulation through the AccessibilityService
        "tap",
        "long_press",
        "swipe",
        "scroll",
        "set_text",
        "click_node",
        "global_action",
        "launch_app",
        "launch_activity",   // launches a specific activity, same trust footprint as launch_app
        "open_url",          // can dial tel:, draft mailto:, hand a URI to any app
        "open_file",         // ACTION_VIEW on a user-supplied path — same surface as launch_app
        "wake_screen",       // acquires wake lock, turns screen on at night

        // Screen reads were UNATTENDED_FORBIDDEN but free
        // interactively: a hostile page (or shared text) could silently pull the
        // foreground app's node text or bitmap into context - OTPs, password managers,
        // private chats - with no tap at all. Same content class as take_photo /
        // record_audio below. "Always Allow" stays available (per-tool, deliberately not
        // NO_ALWAYS_ALLOW) so repeated screen automation does not force a tap per step;
        // the egress tools that could carry the result off-device are NO_ALWAYS_ALLOW.
        "take_screenshot",
        "read_window_tree",
        "find_node",

        // Privacy / hardware actuation
        "take_photo",
        "record_audio",
        "speech_to_text",    // activates the microphone + uploads audio to recognizer
        "verify_fingerprint",
        "share",
        "set_torch",
        "vibrate",
        "set_brightness",
        "set_volume",
        "set_ringer_mode",
        "set_dnd",
        "play_media",
        "stop_media",
        "pause_media",
        "resume_media",
        "seek_media",
        // get_media_status is read-only — no approval needed
        "post_notification",

        // Privacy reads — PII leaves the device into the model's context
        "list_call_log",
        "list_contacts",
        "search_contacts",
        "list_sms_inbox",
        "search_sms",
        // His mail (read-only IMAP): other people's words, PII like the SMS reads above.
        "email_list_unread",
        "email_search",
        "email_read",
        // Calendar reads are the same PII class (schedule, locations, attendees). Unlike the
        // rows above, the tool is deliberately allowed in headless runs — the daily brief
        // fires unattended and needs the agenda; see UNATTENDED_FORBIDDEN's KDoc.
        "calendar_query",

        // Notification listener - the listing reads AND the mutating actions (Phase 7.2):
        // notification content carries OTPs, private messages, and 2FA prompts, so the
        // read is PII leaving the device the same way the contacts/sms reads above are.
        // (The old comment said "read-only listing is free" - reversed deliberately.)
        "list_recent_notifications",
        "list_active_notifications",
        "dismiss_notification",
        "notification_action_click",
        "notification_reply",       // fires a notification's direct-reply RemoteInput action

        // File manager — all ops are side-effecting or read PII from arbitrary paths
        "list_files",
        "read_file",
        "write_binary_file",
        "delete_file",
        "move_file",
        "copy_file",
        "create_directory",
        "file_info",
        "find_files",
        // Batch file ops (item 5.5) — list-or-glob copy / move / delete. Side-effecting
        // over potentially many paths in one call, so each gets the same approval gate as
        // the single-path file tools.
        "batch_copy",
        "batch_move",
        "batch_delete",

        // Telegram outbound — the bot can DM other chats / change its own config
        "telegram_send_message",
        "telegram_send_photo",
        "telegram_send_document",
        "telegram_set_token",
        "telegram_enable",
        "telegram_disable",
        "telegram_add_whitelist",
        "telegram_remove_whitelist",
        "telegram_set_default_chat",
        "telegram_set_assistant",
        "telegram_set_commands",
        "telegram_delete_commands",

        // MCP control — all side-effecting MCP tools require approval.
        // mcp_add and mcp_update are also flagged with "no always-allow" below because a
        // hostile MCP server can exfiltrate everything the LLM has access to and we want
        // a per-call confirmation each time, not a one-shot blanket grant.
        "mcp_add",
        "mcp_update",
        "mcp_delete",
        "mcp_set_enabled",
        "mcp_set_tool_approval",

        // External Automation Intent API — flipping any of these changes who can fire
        // the assistant from outside the app. Privilege-escalation surface, requires
        // approval. Reads (`external_automation_status`) are free.
        "external_automation_set_enabled",
        "external_automation_add_trusted_package",
        "external_automation_remove_trusted_package",

        // Reliability bundle — generate_bug_report writes a file to disk that includes
        // a redacted logcat dump. The redactor catches the common token shapes; we still
        // gate so the user can review what's being created and decide whether to share.
        // check_app_updates is read-only and has no entry here.
        "generate_bug_report",

        // Sub-agents — subagent_dispatch spawns an autonomous LLM run with the parent's
        // tool surface. Approval-required so the user sees the task + tools before
        // delegation happens. list / get / cancel are read-only or user-controlling and
        // have no entry here.
        // (B7: a board item goes to a helper through subagent_dispatch's task_id; room_delegate is gone.)
        "subagent_dispatch",

        // Workflows (Phase 12) — every mutator goes through the existing approval flow
        // with a human-readable summary rendered by WorkflowApprovalRenderer. workflow_run
        // fires immediately on approve, with HARDLINE still applied to every action.
        // workflow_list / workflow_get are read-only and have no entry here.
        "workflow_create",
        "workflow_update",
        "workflow_delete",
        "workflow_set_enabled",
        "workflow_run",

        // Skill import (Phase 16) — pulls a markdown / JSON skill from an arbitrary URL
        // (or from raw text the LLM already fetched via ssh / curl / MCP) and installs
        // it. Whatever is in the skill rides along with the assistant's tool surface,
        // so this is privilege-escalation-adjacent. NO_ALWAYS_ALLOW below.
        "skill_install_from_url",
        "skill_install_from_text",
        "skill_import_from_termux",
        "skill_export_to_termux",

        // JS skills (Phase 18) — run a skill's JavaScript inside a hidden WebView.
        // The script can issue arbitrary network requests on behalf of the user, and may
        // receive a stored secret when the call passes secret_key, so every invocation
        // gets per-call approval. NOT eligible for "Always allow" (NO_ALWAYS_ALLOW
        // below): a standing grant is per-tool, so one earned by a secret-less skill
        // would silently cover later secret-bearing calls.
        "run_js",

        // Native intent tools (Phase 18) — open the system Calendar / Contacts / SMS /
        // Email composer / WiFi settings / Maps app. Each fires a system intent the user
        // finalises in the destination app. Approval gate ensures the user reviews the
        // pre-filled fields before the LLM hands the action off.
        "create_calendar_event",
        "create_contact",
        "send_email_intent",
        "send_sms_intent",
        "open_wifi_settings",
        "show_location_on_map",

        // Direct calendar edits (batch 8): written with no Calendar screen, so the card is
        // where he sees the change. The delete is never remembered (NO_ALWAYS_ALLOW below).
        "calendar_add_event",
        "calendar_update_event",
        "calendar_delete_event",

        // In-app browser write tools (Phase 21 / Pass 2). The browser can carry auth tokens
        // in cookies, so anything that mutates page state OR runs JS is approval-gated. Read
        // tools (open, current_url, screenshot, get_text, get_dom, get_links, back, forward,
        // wait_for) are NOT in this set — reading text out of a page is the same trust level
        // as taking a screenshot or reading any other LLM context. browser_done is the
        // loop-control sentinel and never side-effects.
        "browser_click",
        "browser_type",
        "browser_scroll",
        "browser_submit",
        "browser_select",
        "browser_press_key",
        "browser_eval_js",
        // Composite click+read added in the token-cost optimisation pass — its click
        // side carries the same trust footprint as plain browser_click, so it
        // inherits the same approval gate.
        "browser_click_and_read",

        // web_fetch (item 1.2) — network egress. A bare HTTP GET/POST can exfiltrate
        // anything the LLM puts in the URL / body / headers, so it gets the same
        // approval gate as every other outbound call.
        "web_fetch",
        // web_extract performs the same outbound GET as web_fetch, so it carries the same
        // trust footprint and inherits the same approval gate.
        "web_extract",
        // scrape_web performs the same outbound GET as web_fetch but was
        // registered without any gate; same trust footprint, same interactive gate. (Its
        // factory also sets needsApproval explicitly - the central map that derives gates
        // from ALWAYS_ASK only reaches LocalTools.getTools registrations.)
        "scrape_web",
        // A clipboard read can pull OTPs/passwords into the model
        // context (same rule as the contacts/sms reads below its read side) and writes
        // silently overwrite the user's clipboard; a live pty screen can hold sudo/ssh
        // prompts, and killing a session destroys the user's shell state.
        "clipboard_tool",
        "termux_session_read",
        "termux_session_kill",

        // Phase 25 — Phase 3 second cut. Every mutating tool is approval-gated; the
        // read-only tools (keystore_verify, keystore_list_keys, list_storage_volumes,
        // list_granted_directories, list_zip_contents) are deliberately NOT in this set.
        "send_sms",                 // sends a real SMS — costs money / leaves the device
        "set_wallpaper",            // changes a visible device setting
        "keystore_generate_key",    // creates a hardware key (NO_ALWAYS_ALLOW below)
        "keystore_sign",            // signs arbitrary data with the user's key
        "keystore_encrypt",         // encrypts with the user's key
        "keystore_decrypt",         // decrypts ciphertext (NO_ALWAYS_ALLOW below)
        "keystore_delete_key",      // destroys a key
        "nfc_read_tag",             // opens a foreground reader session
        "nfc_write_tag",            // writes NDEF to a physical tag (NO_ALWAYS_ALLOW below)
        "grant_directory_access",   // persistent read+write to a whole tree (NO_ALWAYS_ALLOW below)
        "zip_files",                // writes an archive to disk / a granted tree
        "unzip_file",               // writes extracted files to disk / a granted tree

        // Enter in another app's focused field (Search, Go, Send, Done) submits whatever is
        // typed there, so it asks like a tap. Password fields are refused by the tool.
        "keyboard_press_key",

        // Media generation (wire-up round) — each call spends money on a remote provider
        // and posts the user's prompt / source images to it.
        "generate_image",
        "edit_image",
        "generate_video",
        "generate_music",
    )

    /**
     * Tools no grant is ever remembered for: the in-app card and the Telegram keyboard drop the
     * "Always Allow" button ([allowsAlwaysAllow]), and an Always grant stored before a tool joined
     * this list no longer covers it. Each one asks whatever its class ([requiresApproval]) and never
     * runs unattended ([allowedUnattended]). What one call does depends on its arguments or reaches
     * past the phone (installing an MCP server or a skill, writing or deleting a path, sending,
     * fetching a URL, running code, writing a memory), so a grant earned by one harmless call must
     * not cover the next. YOLO still covers them, except [ASK_EVEN_IN_YOLO]; "Allow in this chat"
     * does too, except those, [NO_CHAT_GRANT] and a web_fetch write ([chatGrantCovers]); see
     * shouldAutoApproveTool.
     */
    val NO_ALWAYS_ALLOW: Set<String> = setOf(
        "mcp_add",
        // Who counts as the owner on Telegram (see ASK_EVEN_IN_YOLO): never remembered.
        "telegram_set_default_chat",
        "telegram_add_whitelist",
        "telegram_remove_whitelist",
        "telegram_set_token",
        // Saved hosts are addressed by name; a remembered grant would let an injected call
        // repoint a name at another server that later ssh_exec_saved approvals only name.
        "save_ssh_host",
        "mcp_update",
        // Destructive file mutations. The grant is per tool NAME, not
        // per argument, so an "Always allow" earned by delete_file(/tmp/junk) would authorize
        // delete_file(/sdcard/DCIM) for the rest of the install - the same reasoning that keeps
        // the egress tools below out of the rememberable set, applied to a mutation whose
        // argument IS the blast radius. These stay in ALWAYS_ASK, so the tool still prompts;
        // they just cannot be remembered. grant_directory_access is never remembered either,
        // for the weaker property of *writing* anywhere in a tree.
        "delete_file",
        "move_file",
        "batch_delete",
        "batch_move",
        "write_binary_file",
        // Deleting a calendar event: the id is the blast radius, the same reasoning as delete_file.
        "calendar_delete_event",
        // The same for every other tool whose argument is a path it may overwrite: writing a text
        // file, copying onto a destination, zipping or unzipping. Only write_binary_file was here,
        // so an Always earned by one harmless text write covered overwriting any file after.
        "write_text_file",
        "copy_file",
        "batch_copy",
        "zip_files",
        "unzip_file",
        // eval_javascript runs arbitrary code in the QuickJS engine. Even with a wall-clock
        // timeout + a bounded native heap/stack, the code itself is attacker-controllable, so
        // a blanket "Always Allow" would hand unattended cron / Telegram paths a standing
        // arbitrary-code primitive, so no grant for it is remembered.
        "eval_javascript",
        // Phase 16 — skill_install_from_url + skill_install_from_text. The skill body is
        // fetched from an arbitrary URL (or supplied as raw text via any other tool, e.g.
        // ssh_exec / termux_run_command for authenticated servers) and installed against
        // the assistant's tool surface. We require per-call approval every single time so
        // the user reviews the URL / source-label + skill name.
        "skill_install_from_url",
        "skill_install_from_text",
        "skill_import_from_termux",
        // browser_eval_js runs arbitrary JavaScript in a real WebView with the user's
        // cookies, localStorage, and authenticated fetch surface. Even after HARDLINE
        // filters out shell-shaped strings + obvious dynamic-eval patterns, the residual
        // surface is too broad to ever blanket-allow, so no grant for it is remembered.
        "browser_eval_js",
        // Privilege-escalation surfaces no grant is remembered for:
        //  - keystore_generate_key: mints a hardware key that later sign/encrypt calls trust
        //  - keystore_decrypt: turns ciphertext back into plaintext the model then reads
        //  - nfc_write_tag: permanently rewrites a physical tag's contents
        //  - grant_directory_access: persistent read+write to an entire storage tree,
        //    possibly cloud / Downloads / Pictures
        "keystore_generate_key",
        "keystore_decrypt",
        "nfc_write_tag",
        "grant_directory_access",
        // Phase 6.2 — run_js can ship a stored secret (secret_key arg) to third-party JS.
        // An "Always allow" grant is per-TOOL, not per-args, so a grant earned by a
        // secret-less skill would silently authorize a later secret-bearing call.
        // No permanent grant; YOLO and "Allow in this chat" do cover it (shouldAutoApproveTool).
        "run_js",
        // Egress. The grant is per tool, not per host or arguments, so a remembered allow
        // earned by a benign call would authorize a hostile page's POST or message with a
        // destination or body the model chose: none of these is ever remembered. A chat grant
        // covers them in that chat only, and web_fetch's covers its reads, never a write
        // ([chatGrantCovers]).
        "web_fetch",
        "web_extract",
        "scrape_web",
        "browser_open",
        "open_url",
        "download_file",
        "share",
        "telegram_send_message",
        "telegram_send_photo",
        "telegram_send_document",
        "send_sms",
        "send_sms_intent",
        "send_email_intent",
        // Memory writes persist model-authored content into every
        // later prompt: a durable instruction-injection channel, so no grant for it is
        // remembered (the read sibling `memory_search` stays free).
        "memory_tool",
        // A notification's action buttons and direct reply act inside another app as the owner
        // ("Approve sign-in", a reply in a messenger): the same egress class as send_sms.
        "notification_action_click",
        "notification_reply",
    )

    /**
     * Tools that ask on EVERY call, even with YOLO on and even after "Allow in this chat":
     * installing an MCP server or a skill adds code / instructions that persist into every
     * later chat, so the owner reviews each one. Everything else runs under YOLO (the owner's
     * choice); hardline blocks and the unattended policy still apply on top of this.
     */
    val ASK_EVEN_IN_YOLO: Set<String> = setOf(
        "mcp_add",
        "mcp_update",
        "skill_install_from_url",
        "skill_install_from_text",
        "skill_import_from_termux",
        // Who counts as the owner: the bot's token, Default chat and the whitelist decide which chat
        // gets every tool, every Allow and his notifications (TelegramBotConfig.ownerChatId), so a
        // change asks every time, the same reason an MCP server does.
        "telegram_set_default_chat",
        "telegram_add_whitelist",
        "telegram_remove_whitelist",
        "telegram_set_token",
    )

    /**
     * Tools that must never run unattended — i.e. without a LIVE approval channel (headless
     * cron / sub-agent / skill-test runs, workflow + direct-mode fire paths). A stricter
     * tier on top of [NO_ALWAYS_ALLOW]: shell/remote execution, automation authoring,
     * device control, network egress, MCP's relayed tool surface, notification mutators,
     * sensitive readers, secret/signing surfaces, file mutations, PII reads (contacts /
     * SMS / call log), sensor capture, and research egress. `calendar_query` is the one
     * deliberate exemption (the headless daily brief needs the agenda; the egress class
     * stays closed unattended, so calendar content cannot leave the device that way). A
     * scheduled prompt that gets steered
     * (by content it reads back) into one of these would otherwise be a standing
     * remote-code / self-propagation primitive with no human in the loop.
     *
     * Interactive surfaces are unaffected: a user in the app or on Telegram can still
     * approve any of these per-call. See [allowedUnattended] for the combined predicate
     * every unattended consumer must use.
     */
    val UNATTENDED_FORBIDDEN: Set<String> = setOf(
        // The document makers ask nothing (INTERACTIVE_AUTO_APPROVE), so they refuse by themselves
        // (not_present, isInteractiveCaller) in any turn he is not present for: a Telegram group,
        // another person's chat, a room bridged to others, a turn the app wrote. Here: a job,
        // workflow or sub-agent run never fills his Documents folder either.
        "make_document",
        "make_slides",
        "make_spreadsheet",
        // The alarm clock tools ask nothing either and refuse by themselves when he is not present;
        // a job, workflow or sub-agent run never rings his phone (a job reminds him by its own run).
        "set_alarm",
        "set_timer",
        // Direct calendar edits change his calendar with no screen of his own: never without him.
        "calendar_add_event",
        "calendar_update_event",
        "calendar_delete_event",
        // These two fire ACTION_INSERT, which opens a composer the USER has
        // to tap before anything is saved. Unattended there is no tap, so a headless "success"
        // was structurally false: the event/contact never existed. They used to sit in
        // UNATTENDED_ALLOWED_KEEPS, which let scheduled runs report work they cannot do.
        "create_calendar_event",
        "create_contact",
        // Shell / remote execution — arbitrary code on or from the device
        "termux_run_command",
        // Termux file tools: no unattended reads of the home, no unattended writes.
        "termux_read_file",
        "termux_write_file",
        "termux_edit_file",
        "skill_import_from_termux",
        "skill_export_to_termux",
        "termux_session_start",
        "termux_session_send",
        "shizuku_exec",
        "ssh_exec",
        "ssh_exec_saved",
        "ssh_upload",
        "ssh_download",
        // Automation authoring — an unattended run must not create standing automation
        "subagent_dispatch",
        "workflow_create",
        "workflow_update",
        "workflow_delete",
        "workflow_set_enabled",
        "workflow_run",
        "schedule_job",
        "edit_job",
        "delete_job",
        "pause_job",
        "resume_job",
        "trigger_job_now",
        // Device control + personal-data egress on the real device
        "tap",
        "long_press",
        "swipe",
        "scroll",
        "set_text",
        "click_node",
        "send_sms",
        "send_email_intent",
        "send_sms_intent",
        // Telegram control plane
        "telegram_set_token",
        "telegram_enable",
        "telegram_disable",
        "telegram_add_whitelist",
        "telegram_remove_whitelist",
        "telegram_set_default_chat",
        "telegram_set_assistant",
        "telegram_set_commands",
        "telegram_delete_commands",
        // Secrets / signing
        "keystore_sign",
        "keystore_encrypt",
        "keystore_delete_key",
        // Skill JS: stored-secret injection + standing network in a WebView
        "run_js",
        // External-automation trust configuration
        "external_automation_set_enabled",
        "external_automation_add_trusted_package",
        "external_automation_remove_trusted_package",
        // Security round - execution + egress surfaces that must not auto-approve in a
        // run with no live channel: arbitrary code in the workspace sandbox, OTP-bearing
        // notification reads, message egress to model-chosen chats, arbitrary URL
        // downloads, and paid media-generation calls.
        "workspace_shell",
        "workspace_run_background",
        "list_recent_notifications",
        "list_active_notifications",
        "telegram_send_message",
        "telegram_send_photo",
        "telegram_send_document",
        "download_file",
        "generate_image",
        "edit_image",
        "generate_video",
        "generate_music",
        // The un-closed half of the same classes. Network egress with a
        // model-authored destination/body (web_fetch POST, the browser writes, scrape_web)
        // is the data-out channel every unattended exfil chain needs; device control, MCP's
        // control plane, notification mutators, pty/transcription/clipboard readers, and
        // every mcp__ relayed tool (see allowedUnattended) join them. search_web is
        // deliberately absent: its destination is one of the user's own configured
        // providers and scheduled research depends on it.
        "web_fetch",
        "web_extract",
        "scrape_web",
        "browser_click",
        "browser_type",
        "browser_scroll",
        "browser_submit",
        "browser_select",
        "browser_press_key",
        "browser_click_and_read",
        // The browser's READ and navigation tools: an unattended run cannot open its own page
        // (browser_open needs per-call consent), so every read it made was of a page someone else
        // opened - possibly logged in. The ownership check in createBrowserTool covers chats.
        "browser_get_text",
        "browser_get_dom",
        "browser_get_links",
        "browser_snapshot",
        "browser_screenshot",
        "browser_current_url",
        "browser_wait_for",
        "browser_back",
        "browser_forward",
        "open_file",
        "share",
        "global_action",
        "launch_app",
        "launch_activity",
        "open_url",
        "wake_screen",
        "post_notification",
        "mcp_delete",
        "mcp_set_enabled",
        "mcp_set_tool_approval",
        "notification_reply",
        "notification_action_click",
        "dismiss_notification",
        "termux_session_read",
        "termux_session_list",
        "termux_session_kill",
        // The job ledger reads the same terminal logs as termux_session_read, across every
        // surface that runs commands.
        "exec_jobs_list",
        "exec_job_read",
        "transcribe_audio_file",
        "clipboard_tool",
        // A memory written by a run with no human in the loop re-enters
        // every later interactive prompt as content the user never approved: a persistent,
        // model-authored injection channel. The read tool (memory_search) stays free;
        // memory_tool's single name covers read AND write ops, so the name set cannot split
        // it — refused wholesale (over-blocking is the safe direction). Headless runs still
        // receive memory CONTENT through recall injection, never through this tool.
        "memory_tool",
        // 2026-10-03 security pass - the classes left reachable by name-set gaps:
        //  * file mutations (write / delete / move / copy / zip / batch / mkdir / scan) can
        //    rewrite or destroy user data; a steered headless run must not mutate storage
        //    silently. Headless file READS stay free - that is the automation value.
        //  * PII reads (contacts / SMS / call log) pull personal data into a run with no
        //    human reviewing it - the same rule the notification reads above already get.
        //  * sensor capture (microphone / camera) is a real-world eavesdropping primitive.
        //  * research egress follows arbitrary links; keep the egress class closed.
        // Interactive surfaces are untouched: every one of these still runs with a live
        // approval channel (per-call, or Always-Allow where eligible).
        "write_text_file",
        "write_binary_file",
        "delete_file",
        "move_file",
        "copy_file",
        "batch_copy",
        "batch_delete",
        "batch_move",
        "zip_files",
        "unzip_file",
        "create_directory",
        "scan_media",
        "save_ssh_host",
        "delete_ssh_host",
        "list_contacts",
        "search_contacts",
        "list_sms_inbox",
        "search_sms",
        "list_call_log",
        "email_list_unread",
        "email_search",
        "email_read",
        "record_audio",
        "speech_to_text",
        "take_photo",
        // Full-protocol round - the 2026-10-03 sensor pass missed the sibling capture:
        // a steered headless run could screenshot the live screen (OTP popups, private
        // apps) and persist it into the conversation + shared Pictures/ storage. Same
        // class as take_photo/record_audio, so same rule; interactive stays free.
        "take_screenshot",
        // Deliberately NOT in ALWAYS_ASK: deep_research is search-driven
        // and spontaneous like search_web (web_fetch/web_extract fetch arbitrary
        // user-supplied URLs and stay gated); unattended runs are refused above.
        "deep_research",
        // The un-closed halves of the classes above:
        //  * Enter in ANY focused app's field (same device-control class as tap/set_text,
        //    already forbidden).
        //  * accessibility screen text: read_window_tree / find_node dump the live screen's
        //    node text (OTP banners, private apps) — the class take_screenshot was locked
        //    for; interactive stays free, matching take_screenshot's posture.
        //  * precise location is the steadiest pointer to home/work (the brief's weather path
        //    takes a plain city string instead).
        //  * workspace file mutators mirror the file-mutation rule (headless reads stay free).
        //  * physical device-state mutators, a logcat-ZIP writer, and TOFU/NFC state are
        //    visible side effects no headless run needs a channel-less path to.
        "keyboard_press_key",
        "read_window_tree",
        "find_node",
        "get_location",
        "workspace_write_file",
        "workspace_edit_file",
        "workspace_create_folder",
        "generate_bug_report",
        "set_wallpaper",
        "set_torch",
        "set_brightness",
        "set_volume",
        "set_ringer_mode",
        "set_dnd",
        "play_media",
        "resume_media",
        // The media pair left the deliberate keep: play_media accepts
        // https:// sources and resume restarts a stored one, so a steered headless run
        // could beacon through a model-chosen URL. pause/stop/seek stay keeps (inert -
        // they only touch an existing session and fetch nothing).
        "vibrate",
        "ssh_forget_host_key",
        "nfc_read_tag",
        // 2026-10-07 protocol - the reads never covered by a prior decision: chat
        // search, titles, device/network info and sensor reads put personal data into
        // a run with no human watching; a biometric prompt with nobody to answer can
        // hang the run. Deliberate keeps are preserved and pinned in
        // ToolApprovalDefaultsTest: media transport + intent hand-offs (a deliberate
        // decision) and memory_search (recall injection reaches headless runs anyway).
        "conversation_search",
        "recent_chats",
        "get_wifi_info",
        "get_telephony_info",
        "read_sensor",
        "verify_fingerprint",
        // ask_user needs a live human: in a headless run it would
        // hang until the turn budget expires. (Interactive stays frictionless.)
        "ask_user",
    )

    /**
     * The combined unattended predicate: true when [toolName] may run in a run with no
     * live approval channel.
     *
     * DEFAULT DENY. The old predicate was "not in a denylist", so
     * every tool that nobody remembered to list ran headless. Now:
     *  - [NO_ALWAYS_ALLOW] / [UNATTENDED_FORBIDDEN] / `mcp__*` are always refused;
     *  - read classes ([AUTO_APPROVED_POLICY_CLASSES]) are allowed (headless reads are the
     *    automation value);
     *  - the reviewed, documented keeps in [UNATTENDED_ALLOWED_KEEPS] are allowed;
     *  - everything else - including any unclassified/unknown future tool - is refused.
     * Deliberately separate from [allowsAlwaysAllow]: the interactive "Always Allow"
     * question and the unattended question have different answers.
     */
    fun allowedUnattended(toolName: String): Boolean {
        if (toolName in NO_ALWAYS_ALLOW) return false
        if (toolName in UNATTENDED_FORBIDDEN) return false
        // The mcp__ namespace is an opaque, server-defined surface -
        // a name set cannot enumerate it, so none of it runs without a live channel.
        if (toolName.startsWith("mcp__")) return false
        if (toolName in UNATTENDED_ALLOWED_KEEPS) return true
        // Unclassified tools fail closed.
        val policyClass = TOOL_POLICY_CLASSES[toolName] ?: return false
        return policyClass in AUTO_APPROVED_POLICY_CLASSES
    }

    /**
     * The ONLY tools a recorded-workflow grant may ever cover.
     *
     * Teach-by-demonstration needs exactly these four plus the wait primitive. A closed set means a
     * crafted or corrupted definition cannot widen its own grant to shell, remote execution,
     * secrets or device control - the grant is a whitelist inside a whitelist.
     */
    val RECORDED_GRANTABLE: Set<String> = setOf(
        "launch_app",
        "click_node",
        "set_text",
        "scroll",
        me.rerere.rikkahub.workflow.model.WAIT_ACTION_TOOL,
    )

    /**
     * May this action run in an unattended workflow fire?
     *
     * [grant] is the create-time approval carried by a recorded workflow; [grantedActionsHash] is the
     * hash of the definition's CURRENT action list. All three must hold:
     *
     *  - the tool is ordinarily allowed unattended (unchanged default), OR
     *  - the tool is one of [RECORDED_GRANTABLE], the grant names it, and the grant's hash still
     *    matches the action list it was issued for.
     *
     * The hash check is what makes the grant a review of a SPECIFIC sequence: edit one argument and
     * the workflow reverts to `unattended_forbidden` instead of running something the user never saw.
     * Hardline blocking still runs before this and is unaffected.
     */
    fun allowedInWorkflowAction(
        toolName: String,
        grant: me.rerere.rikkahub.workflow.model.RecordedGrant?,
        grantedActionsHash: String,
    ): Boolean {
        // Workflows use the SAME predicate as a direct-mode cron job.
        // They previously used allowedUnattended, which excluded post_notification, so an
        // unreviewed cron job could post a notification while a user-approved workflow could not:
        // a policy inversion, not a safety property.
        if (allowedInDirectJob(toolName)) return true
        if (grant == null) return false
        if (grant.actionsHash != grantedActionsHash) return false
        if (toolName !in RECORDED_GRANTABLE) return false
        if (grant.tools.any { it !in RECORDED_GRANTABLE }) return false
        return toolName in grant.tools
    }

    /**
     * User-authored direct-mode job actions.
     * Same tiers as [allowedUnattended] EXCEPT `post_notification`: the direct-mode runner
     * executes a literal, user-authored action list (no model runs at fire time), and
     * posting the job's own configured notification is the feature itself - the 03-F
     * classification made every direct-mode job with a notification action fail with
     * `unattended_forbidden`. LLM-driven headless runs keep the refusal via
     * [allowedUnattended].
     */
    fun allowedInDirectJob(toolName: String): Boolean =
        allowedUnattended(toolName) || toolName == "post_notification"

    /**
     * Pinned approvals (DOCS/threat-model.md): the tools one exact call of which he may pin on a
     * scheduled job, after approving it once. Each pin covers that call with exactly its
     * arguments, so a run cannot widen it.
     */
    val PIN_EXACT_TOOLS: Set<String> = setOf("web_fetch", "termux_run_command")

    /** The reads a job may be pinned to make while he is away: the whole personal-data family. */
    val PIN_READ_TOOLS: Set<String> = TOOL_FAMILIES.getValue("personal data reads")

    /**
     * Unattended keeps a sealed run still refuses: they send a model-chosen query out, the same
     * as search_web (a digest search; a map search through the maps app and its provider).
     */
    private val SEALED_REFUSED_KEEPS: Set<String> = setOf("research_digest", "show_location_on_map")

    /**
     * May [toolName] run in a SEALED run (a job run with any pin: a read of his notifications,
     * SMS or mail, or an exact call that can read private data too)? What it reads is outside
     * text, so nothing may leave: only local reads
     * (READ_ONLY) and the reviewed keeps, plus tool_search and get_weather (a fixed provider,
     * a city). search_web, every fetch and every send is refused. The run's own pinned reads and
     * exact pins are checked by the caller; a parked run's one-time approval does not count.
     */
    fun allowedInSealedRun(toolName: String): Boolean {
        if (toolName in NO_ALWAYS_ALLOW || toolName in UNATTENDED_FORBIDDEN) return false
        if (toolName.startsWith("mcp__")) return false
        if (toolName == TOOL_SEARCH_NAME || toolName == "get_weather") return true
        if (toolName in UNATTENDED_ALLOWED_KEEPS) return toolName !in SEALED_REFUSED_KEEPS
        return TOOL_POLICY_CLASSES[toolName] == ToolPolicyClass.READ_ONLY
    }

    /**
     * Shell and remote-shell tools: approvable for the current chat, never permanently.
     *
     * The grant is per tool NAME, and a shell command's arguments are its whole blast radius - the
     * same reasoning that keeps delete_file out of the rememberable set, applied to something
     * strictly more powerful. A permanent grant earned by one harmless command turned every later
     * prompt injection (a web page, a forwarded message) into silent command execution. A chat
     * grant still saves re-approving each step of a terminal task, and ends with the chat.
     *
     * The workspace shell is a proot sandbox with its own per-workspace approval toggle in the
     * workspace settings; it is listed here so an approval CARD never offers the one-tap
     * permanent grant, while the deliberate settings toggle stays.
     */
    val CHAT_SCOPE_ONLY: Set<String> = setOf(
        // A delegated child runs headless, where reads that ask in a chat are auto-approved; a
        // standing grant here would let any later turn read files through a child unprompted.
        "subagent_dispatch",
        "termux_run_command",
        "termux_write_file",
        "termux_edit_file",
        "skill_export_to_termux",
        "termux_session_start",
        "termux_session_send",
        "shizuku_exec",
        "ssh_exec",
        "ssh_exec_saved",
        "workspace_shell",
        "workspace_run_background",
    ) + DEVICE_AND_PII_CHAT_SCOPE

    /**
     * Device control, typing, clipboard, personal-data reads and sensors: like the shells above,
     * one permanent grant would let any later injected page act as the owner on his own phone
     * (open a messenger, type, tap Send) or read his messages, contacts and location forever.
     * "Allow in this chat" still saves re-approving each step of one task.
     */
    private val DEVICE_AND_PII_CHAT_SCOPE: Set<String>
        get() = setOf(
            "tap", "long_press", "swipe", "scroll", "set_text", "click_node", "global_action",
            "launch_app", "launch_activity", "open_url", "open_file", "wake_screen",
            "keyboard_press_key",
            "clipboard_tool",
            "list_call_log", "list_contacts", "search_contacts", "list_sms_inbox", "search_sms",
            "list_recent_notifications", "list_active_notifications", "dismiss_notification",
            "email_list_unread", "email_search", "email_read",
            "take_photo", "record_audio", "speech_to_text", "get_location",
            // Browser actions on a page the owner is signed in to: a permanent grant let any later
            // injected page click, type and submit as him on every such site, unasked
            // (set_text and tap were already chat-scoped; their browser twins were not).
            "browser_type", "browser_click", "browser_submit", "browser_select", "browser_press_key",
            "browser_click_and_read",
        )

    /**
     * Shell tools whose "Allow" covers one task, not the chat ([ToolApprovalAllowList]): it ends
     * when the task does or after 15 idle minutes. A chat-long grant let every later command run
     * unseen, including ones steered hours later by a page the agent read. Built from the shell
     * tools' base lists ([ShellApprovalText.TOOLS]: Termux, Shizuku and ssh) plus the skill export.
     */
    val TASK_SCOPED_GRANTS: Set<String> = ShellApprovalText.TOOLS + "skill_export_to_termux"

    /**
     * Tools whose need for approval depends on the arguments (termux_read_file asks only outside
     * Termux home), so a grant earned by one call's arguments must not cover another's.
     */
    val ARGUMENT_SCOPED: Set<String> = setOf("termux_read_file")

    /**
     * The only calls the owner's own latest message consents to, so they run without a second
     * card, and why each is safe. The consent covers that one call only: the hardline floor, the
     * unattended refusal and the grant scope (chat at most) are unchanged, outside text in the chat
     * he has not cleared cancels it, and it never applies to a message he did not type.
     */
    val OWNER_REQUEST_CONSENT: Map<String, String> = mapOf(
        "memory_tool" to "\"Remember X\" in his own message: create only; edit and delete still ask",
        "subagent_dispatch" to "\"@Name\" of his own roster agent in his own message: only the agents he " +
            "named, with the tools he set them up with (a call that passes its own tools list asks)",
    )

    /**
     * Tools whose grants pause while outside text (a page, an SMS, a sub-agent's report) that
     * reached the chat is not cleared by his "I trust this chat" ([ShellRisk.untrustedSourceInChat]):
     * sending, spending, fetching a URL (which can carry data out), MCP calls, and every
     * call that acts outward or lasts ([OutwardActions]: a sub-agent dispatch, a job, a workflow,
     * a memory write, a delete with no undo, a link the turn did not show), and a recording, a
     * dictation or a photo ([OutwardActions.CAPTURE], a shell's [ShellRisk.Flag.CAPTURE]). The
     * text may have been written to steer exactly this call; a grant given before it came in must
     * not cover it. [seen] is what vouches for a link ([ShellRisk.linksSeenInChat]). Shell tools have
     * their own review (ShellRisk) with the same effect.
     */
    internal fun asksAfterOutsideText(
        toolName: String,
        inputJson: String = "{}",
        seen: OutwardActions.Seen = OutwardActions.Seen(),
    ): Boolean =
        toolName.startsWith("mcp__") ||
            toolName in OutwardActions.CAPTURE ||
            ShellRisk.Flag.CAPTURE in ShellRisk.assess(toolName, inputJson) ||
            toolName in HeadlessConversations.SUBAGENT_INHERITABLE ||
            TOOL_POLICY_CLASSES[toolName] in setOf(ToolPolicyClass.WRITE_REMOTE, ToolPolicyClass.SPEND) ||
            OutwardActions.actsOutwardOrLasts(toolName, inputJson, seen)

    /**
     * Tools no "Allow in this chat" ever covers, and whose card and Telegram keyboard don't offer
     * one: each call asks (YOLO in his own chat still approves it, his rule). A calendar delete has
     * no trash and syncs away, so a grant earned by one event must not delete the next.
     */
    val NO_CHAT_GRANT: Set<String> = setOf("calendar_delete_event")

    /**
     * Whether "Allow in this chat" may cover this call. web_fetch's grant covers reads (GET, HEAD)
     * only: a POST, PUT, PATCH or DELETE changes something on a server, so each one asks.
     * [NO_CHAT_GRANT] tools are never covered.
     */
    internal fun chatGrantCovers(toolName: String, inputJson: String): Boolean {
        if (toolName in NO_CHAT_GRANT) return false
        if (toolName != "web_fetch") return true
        val args = try {
            kotlinx.serialization.json.Json.parseToJsonElement(inputJson.ifBlank { "{}" }) as? kotlinx.serialization.json.JsonObject
        } catch (e: kotlinx.serialization.SerializationException) {
            android.util.Log.w("ToolApprovalDefaults", "unreadable web_fetch arguments; the grant does not cover them", e)
            return false
        }
        return !me.rerere.rikkahub.data.ai.tools.local.webFetchWrites(args)
    }

    /**
     * True when no grant ("Allow in this chat", Always) may cover this call, so it asks: a shell
     * call its review flags ([shellReviewSuspends]), a call proposed after outside text
     * ([outsideText], [asksAfterOutsideText]), YOLO's [tripwire], or a call a chat grant never
     * covers ([chatGrantCovers]).
     */
    internal fun grantPaused(
        toolName: String,
        inputJson: String,
        shellReviewSuspends: Boolean,
        outsideText: Boolean,
        tripwire: Boolean,
    ): Boolean = shellReviewSuspends || outsideText || tripwire || !chatGrantCovers(toolName, inputJson)

    /**
     * C1: whether his "Allow <host> for this task" covers this call, so it runs without a card. Only
     * a termux_run_command that matches [HostGrantGrammar] (a bare curl or wget GET or HEAD to
     * stdout, maybe piped into one filter) whose one flag ([flags]) is the network one, to a host
     * with a live grant ([grant]: his, in a turn he is in, ChatToolAutoApproval.hostGrantLive).
     * Fix round 2: once anything since the grant was made would pause it ([pausedSince]:
     * ShellRisk.hostGrantPausedSince over the grant's whole life), it is paused for good ([pause])
     * until he grants again; a personal read earlier in this turn pauses it too.
     */
    internal fun hostGrantCovers(
        toolName: String,
        inputJson: String,
        flags: Set<ShellRisk.Flag>?,
        grant: (host: String) -> ToolApprovalAllowList.HostGrant?,
        pausedSince: (host: String, origin: String) -> Boolean,
        pause: (host: String) -> Unit,
        personalReadThisTurn: () -> Boolean,
    ): Boolean {
        if (flags != setOf(ShellRisk.Flag.NETWORK)) return false
        val host = ShellRisk.hostGrantTarget(toolName, inputJson) ?: return false
        val live = grant(host) ?: return false
        if (live.paused) return false
        if (pausedSince(host, live.origin)) {
            pause(host)
            return false
        }
        return !personalReadThisTurn()
    }

    /**
     * C1: the host the card for [tool] offers "Allow <host> for this task" for, or null: a call
     * whose one flag is the network one, proposed with no uncleared outside text in the chat, reading one
     * host ([ShellRisk.hostGrantTarget]).
     */
    internal fun hostGrantOffered(tool: me.rerere.ai.ui.UIMessagePart.Tool): String? {
        val review = ShellRisk.cardReview(tool) ?: return null
        if (review.untrustedSource != null || review.flags != setOf(ShellRisk.Flag.NETWORK)) return null
        return ShellRisk.hostGrantTarget(tool.toolName, tool.input)
    }

    /** What the second button of an approval card grants: the chat, the task, or one host for the task. */
    data class GrantOffer(val scope: Scope, val host: String? = null) {
        enum class Scope { CHAT, TASK, HOST }
    }

    /**
     * The standing grant an approval card offers for [tool], or null when it offers none. One rule
     * for the phone's card (ChatMessageTools) and the web companion, which shows the same button and
     * refuses a chat grant the card would not offer. None for the install tools that ask every call,
     * the argument-scoped ones, [NO_CHAT_GRANT], workspace tools, a press on a sensitive control, or a
     * flagged shell call (unless it is a read of one host, which offers that host for the task).
     */
    fun grantOffer(tool: me.rerere.ai.ui.UIMessagePart.Tool): GrantOffer? {
        val hostGrant = hostGrantOffered(tool)
        val offered = tool.toolName !in ARGUMENT_SCOPED &&
            tool.toolName !in ASK_EVEN_IN_YOLO &&
            tool.toolName !in NO_CHAT_GRANT &&
            !me.rerere.rikkahub.data.preferences.isWorkspaceToolName(tool.toolName) &&
            (ShellRisk.cardReview(tool)?.suspendsGrant != true || hostGrant != null) &&
            SensitiveTargets.of(tool) == null
        return when {
            !offered -> null
            hostGrant != null -> GrantOffer(GrantOffer.Scope.HOST, hostGrant)
            tool.toolName in TASK_SCOPED_GRANTS -> GrantOffer(GrantOffer.Scope.TASK)
            else -> GrantOffer(GrantOffer.Scope.CHAT)
        }
    }

    fun allowsAlwaysAllow(toolName: String): Boolean =
        // An MCP server's tools are its own: their text can change with any sync, and a server can
        // be swapped behind the same name, so a grant never outlives the chat.
        !toolName.startsWith("mcp__") && grantableBeyondChat(toolName)

    /**
     * The name lists of [allowsAlwaysAllow], without the MCP rule: false for a tool that must
     * never be blanket-approved anywhere. MCP approval uses it to keep hardline names asking.
     */
    fun grantableBeyondChat(toolName: String): Boolean =
        toolName !in NO_ALWAYS_ALLOW && toolName !in CHAT_SCOPE_ONLY && toolName !in ARGUMENT_SCOPED

    /**
     * screen-READ tools get a scoped, time-boxed grant instead of
     * a blanket app-wide "Always Allow": a hostile turn could otherwise read every app on
     * the phone forever. Their "Always Allow" becomes an 8-hour grant for the package that
     * is on screen at approval time (ChatApprovalController.grantAlwaysScope), and the
     * auto-approval check only passes for the CURRENT foreground package holding a live
     * grant (ChatService), so switching apps re-prompts.
     */
    val SCOPED_SCREEN_TOOLS: Set<String> = setOf(
        "take_screenshot",
        "read_window_tree",
        "find_node",
    )

    fun isScopedScreenTool(toolName: String): Boolean = toolName in SCOPED_SCREEN_TOOLS

    /**
     * True if [toolName] requires a live approval channel in a foreground chat.
     *
     * DEFAULT DENY. The old rule was a 148-name denylist
     * (`name in ALWAYS_ASK`), so a new tool was auto-approved until someone remembered to
     * add it. Now:
     *  - [ALWAYS_ASK] (explicit per-call gates, PII reads, egress, destructive actions),
     *    [NO_ALWAYS_ALLOW] (never remembered) and `mcp__*` always prompt;
     *  - the reviewed [INTERACTIVE_AUTO_APPROVE] exceptions stay frictionless;
     *  - read classes ([AUTO_APPROVED_POLICY_CLASSES]) stay frictionless;
     *  - every side-effecting class requires approval, and an UNCLASSIFIED name fails
     *    closed (prompt) so a forgotten metadata row cannot ship an ungated tool.
     */
    fun requiresApproval(toolName: String): Boolean {
        if (toolName in NO_ALWAYS_ALLOW) return true
        if (toolName in ALWAYS_ASK) return true
        if (toolName.startsWith("mcp__")) return true
        if (toolName in INTERACTIVE_AUTO_APPROVE) return false
        // Unclassified tools fail closed.
        val policyClass = TOOL_POLICY_CLASSES[toolName] ?: return true
        return policyClass !in AUTO_APPROVED_POLICY_CLASSES
    }

    /**
     * Whether [toolName] may run in a concurrent tool batch.
     *
     * The tool definition's own `parallelSafe` flag is not enough: several side-effecting
     * tools declare true, and an unknown name defaults to false in the definition but is not
     * evidence of safety. Consent comes from the policy METADATA: only pure reads
     * ([AUTO_APPROVED_POLICY_CLASSES]) may overlap. Everything else - writes, remote sends,
     * spend, privileged actions, MCP-relayed tools - serializes in the model's original order
     * so a malformed batch can never fire two mutations at once.
     */
    fun isParallelSafeByPolicy(toolName: String): Boolean {
        if (toolName.startsWith("mcp__")) return false
        // Two tools are classified by their dominant read path but have
        // write branches, so the class alone would let two mutations overlap:
        //  - clipboard_tool is READ_ONLY yet its set branch writes the system clipboard;
        //  - download_file is REMOTE_READ yet it writes a file to disk.
        // Neither is an approval bypass (both stay ALWAYS_ASK/FORBIDDEN unattended); the defect is
        // only that parallel batching treated them as side-effect free.
        if (toolName in PARALLEL_UNSAFE_TOOLS) return false
        val policyClass = TOOL_POLICY_CLASSES[toolName] ?: return false
        return policyClass in AUTO_APPROVED_POLICY_CLASSES
    }

    /**
     * Tools whose policy class understates their effects; they must never be batched in parallel
     * even though the class says read-only. Kept next to the predicate it guards.
     */
    internal val PARALLEL_UNSAFE_TOOLS: Set<String> = setOf(
        "clipboard_tool",
        "download_file",
        // save_png writes a PNG and takes one of the 30 files a day.
        "render_chart",
    )
}
