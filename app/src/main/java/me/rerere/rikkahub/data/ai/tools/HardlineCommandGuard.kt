package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The "hardline" tier — unconditional command blocklist.
 *
 * Patterns here are blocked BEFORE any approval prompt and BEFORE any allow-list check.
 * Even if the user has granted "Always Allow" for the parent tool (e.g. termux_run_command),
 * a hardline-matching command never runs. There is no way to override hardline through the
 * UI — that's the whole point. If the user genuinely needs to run something on this list,
 * they should run it themselves in a terminal, not through the agent.
 *
 * The list is deliberately tiny: only commands with no recovery path.
 *   - deleting /, $HOME, /home or /root, or a system folder (/etc, /usr, /var, /bin, /sbin,
 *     /boot, /lib) itself or everything in it
 *   - inside a system folder, a recursive delete, a target the shell expands (* ? [ { $ or a
 *     backtick) or an rm that names more than one file; a plain rm of one named file there
 *     goes to the approval card
 *   - the phone's shared storage (/sdcard, /storage/emulated/0 and their standard folders)
 *   - wiping an app's data: pm clear, pm uninstall without -k
 *   - raw block device overwrites (dd of=/dev/sd*, > /dev/sd*)
 *   - kernel shutdown / reboot / halt
 *   - fork bomb
 *   - kill with -1 as the target, which signals every process (`kill -9 -1`, `kill 1234 -1`,
 *     bare `kill -1`); `kill -1 <pid>` only sends SIGHUP to that process and runs
 *   - encoded-payload-piped-to-shell (base64 -d | sh, printf '\xNN' | sh, eval $(…))
 *
 * Threat model: this is the lazy-mistake floor, NOT an adversarial-payload floor.
 * Variable indirection (`c=rm; \$c -rf /`), heredocs, parameter expansion tricks, and
 * obfuscation chains aren't catchable with regex and are out of scope. If the model is
 * actively trying to circumvent the user, the protection is per-tool approval and the
 * user noticing the prompt — not a regex floor.
 *
 * Recoverable-but-costly things (git reset --hard, rm -rf /tmp/x, rm /var/log/old.log,
 * chmod -R 777) stay in the regular approval-required flow — the user can choose to allow them.
 *
 * Inspired by the same shape Hermes Agent uses for its hardline floor.
 */
object HardlineCommandGuard {

    /**
     * Match a regex anchored to "command position" — start of string, after `;` `&` `|`
     * newline or backtick, after `$(`, optionally after `sudo` / `env VAR=val` / wrappers
     * like `exec`, `nohup`, `setsid`, `time`. Without this, "echo reboot" would match the
     * shutdown rule.
     *
     * Includes the SHELL_EVAL alternation so commands smuggled inside `bash -c "…"` /
     * `sh -c '…'` are also caught. Without this, the model could trivially escape the
     * shutdown / reboot / mkfs rules by wrapping them in a shell-eval invocation.
     */
    private const val CMD_POS_BARE = "(?:^|[;&|\\n`]|\\\$\\()"
    // `busybox sh -c "…"` is a common Android invocation form, hence the optional
    // busybox prefix. `ash` is BusyBox's default shell.
    private const val SHELL_EVAL_OPEN =
        "\\b(?:busybox\\s+)?(?:bash|sh|zsh|dash|ksh|csh|tcsh|ash)\\s+(?:-[a-zA-Z]+\\s+)*-c\\s+[\"']"

    private const val CMD_POS =
        "(?:(?:" + CMD_POS_BARE + ")|(?:" + SHELL_EVAL_OPEN + "))" +
        "\\s*" +
        "(?:sudo\\s+(?:-[^\\s]+\\s+)*)?" +
        "(?:env\\s+(?:\\w+=\\S*\\s+)*)?" +
        "(?:(?:exec|nohup|setsid|time)\\s+)*" +
        "\\s*" +
        // Optional absolute-path prefix so /usr/sbin/shutdown matches the same way bare
        // 'shutdown' does. The greedy `[\w./_-]*/` consumes everything up to the last
        // slash so the trailing command name is what's matched by the (cmd1|cmd2) group.
        "(?:[\\w./_-]*/)?"

    /** End-of-path anchor — whitespace, end-of-string, or shell-eval closing quote. */
    private const val PATH_END = "(?:\\s|[\"']|\$)"

    /**
     * The phone's shared storage and its standard top-level folders. On Android this - photos,
     * documents, app data under Android/ - is what cannot be recovered; /etc and /usr are not even
     * writable by an app. Lowercase: [checkCommand] lowercases its input before matching.
     */
    private const val SHARED_STORAGE =
        "(?:/sdcard|/mnt/sdcard|/storage/emulated/0|/storage/self/primary" +
            // Termux's ~/storage links point into shared storage: dcim is every photo.
            "|(?:~|\\\$home|\\\$\\{home\\})/storage(?:/(?:shared|dcim|downloads|pictures|music|movies|external-\\d+))?" +
            "|\\\$external_storage|\\\$\\{external_storage\\})" +
            "(?:/(?:dcim|pictures|download|downloads|documents|movies|music|android))?"

    /** Termux's own home and its installed packages: wiping either loses every file and tool in it. */
    private const val TERMUX_ROOTS =
        "(?:/data/(?:data|user/0)/com\\.termux/files(?:/home|/usr)?|\\\$prefix|\\\$\\{prefix\\})"

    /**
     * The rm command word. The lookbehind skips the `--rm` flag of `docker run --rm` and
     * `podman run --rm`, which deletes nothing on the host.
     */
    private const val RM_WORD = "(?<!--)\\brm"

    /**
     * Any arguments before the target: `rm -rf build ~` deletes home as surely as `rm -rf ~`. The
     * arguments stop at a command separator or a newline, so a later command's path is not this
     * rm's target.
     */
    private const val RM_TAIL = "[ \\t]+(?:[^\\s;&|]+[ \\t]+)*"

    private const val RM_ARGS = RM_WORD + RM_TAIL

    /**
     * [RM_ARGS] for an rm that deletes recursively: -r or -R (the input is lowercased) in any
     * short-option cluster, or --recursive and its shortened forms, anywhere before the next
     * command separator or newline. Options may follow the target: `rm /etc/x -rf` is recursive.
     * An option written in quotes (`'-r'`, `"-r"`, `$'-r'`) is still an option.
     */
    private const val RECURSIVE_RM_ARGS =
        RM_WORD + "(?=[^\\n;&|]*[ \\t]\\\$?[\"']?-(?:[a-z]*r[a-z]*|-r[a-z]*)\\b)" + RM_TAIL

    /** System folders: a recursive or wildcard delete inside them takes the system with it. */
    private const val SYSTEM_DIRS = "(?:/etc|/usr|/var|/bin|/sbin|/boot|/lib)"

    /** The start of a path in a system folder, bare or quoted: `/etc`, `"/etc`, `$'/etc`. */
    private const val SYSTEM_TARGET = "\\\$?[\"']?" + SYSTEM_DIRS

    /**
     * A plain rm option: -f, -iv, --force, --interactive=never, or `--`. A quote may close it, as
     * at the end of `sh -c 'rm /etc/x -f'`.
     */
    private const val PLAIN_RM_OPTION = "-[a-z=-]+[\"']*(?![^\\s;&|])"

    /**
     * One file an rm names: any word that is not a [PLAIN_RM_OPTION] or a redirection
     * (`2>/dev/null`, or the target of `> log`). An option written in quotes, with escapes or
     * through a variable (`'-r'`, `$'\x2dr'`, `$opt`) is not plain, so it counts as a file.
     */
    private const val RM_FILE_ARG =
        "(?<![<>])[ \\t]+(?![0-9]*[<>])(?!" + PLAIN_RM_OPTION + ")[^\\s;&|]+"

    /** Words of the same command skipped on the way to the next [RM_FILE_ARG]. */
    private const val RM_SKIPPED_ARGS = "(?:[ \\t]+[^\\s;&|]+)*?"

    /** Interpreters a decoded payload must not be piped into, with or without a path. */
    private const val INTERPRETER =
        "(?:eval\\b|(?:[\\w./-]*/)?(?:bash|sh|zsh|dash|ksh|csh|ash|python[0-9.]*|perl|ruby|node|php)\\b)"

    private val IGNORE_CASE = setOf(RegexOption.IGNORE_CASE)

    /** (regex, human-readable reason) pairs. Reason is surfaced in the block envelope. */
    private val PATTERNS: List<Pair<Regex, String>> = listOf(
        // rm -rf the root filesystem or everything in it. The root may be quoted: `rm -rf "/"` is
        // the same command.
        Regex(RM_ARGS + "[\"']?(/|/\\*|/\\s*\\*)" + PATH_END, IGNORE_CASE) to
            "recursive delete of root filesystem",
        // Shared storage, its root or a standard folder (quoted or not). Files and folders INSIDE
        // those stay deletable: only the whole tree is a no-recovery mistake.
        Regex(RM_ARGS + "[\"']?" + SHARED_STORAGE + "(?:/\\*?)?[\"']?" + PATH_END, IGNORE_CASE) to
            "delete of shared storage (photos, documents, app data)",
        Regex(RM_ARGS + "[\"']?" + TERMUX_ROOTS + "(?:/\\*?)?[\"']?" + PATH_END, IGNORE_CASE) to
            "delete of Termux's home or installed packages",
        Regex("\\bfind\\s+[\"']?" + SHARED_STORAGE + "/?[\"']?\\s[^\\n;&|]*-delete\\b", IGNORE_CASE) to
            "find -delete over shared storage",
        // Wiping an app's data, or uninstalling it without -k (keep data): no undo for either.
        Regex(CMD_POS + "(?:pm|cmd\\s+package)\\s+clear\\b", IGNORE_CASE) to
            "wipe of an app's data (pm clear)",
        Regex(CMD_POS + "(?:pm|cmd\\s+package)\\s+uninstall\\b(?![^\\n;&|]*\\s-k\\b)", IGNORE_CASE) to
            "uninstall that deletes the app's data (use -k to keep it)",
        // /home and /root: only the dir itself, not descendants — users have legitimate
        // reasons to nuke a folder under /home/user, but never to nuke /home as a whole.
        Regex(RM_ARGS + "(/home|/root)(/\\*?)?" + PATH_END, IGNORE_CASE) to
            "recursive delete of home root",
        // /etc, /usr, /var, /bin, /sbin, /boot, /lib: the folder itself or everything directly in
        // it, with or without -r. No chore deletes /etc or /usr/* through an agent.
        Regex(RM_ARGS + SYSTEM_TARGET + "(?:/\\*?)?[\"']?" + PATH_END, IGNORE_CASE) to
            "delete of a system directory",
        // Inside a system folder, a recursive delete takes a whole tree: `rm -rf /var/lib/mysql`,
        // `rm -rf /etc/nginx`. A plain rm of one named file (`rm /var/log/old.log`, an apt list or
        // a stale config) is an ordinary server chore and goes to the approval card instead.
        Regex(RECURSIVE_RM_ARGS + SYSTEM_TARGET + "(?:/\\S*)?" + PATH_END, IGNORE_CASE) to
            "recursive delete inside a system directory (a plain rm of one named file there asks for approval instead)",
        // A target the shell expands (* ? [ { $ or a backtick) names no file the user can check
        // on the card: `rm -f /usr/bin/*` empties the folder without -r.
        Regex(RM_ARGS + SYSTEM_TARGET + "/[^\\s;&|]*[*?\\[{\$`]", IGNORE_CASE) to
            "wildcard or variable delete inside a system directory (a plain rm of one named file there asks for approval instead)",
        // An rm that names a path in a system folder may name only that one file:
        // `rm /etc/passwd /etc/shadow /usr/bin/sudo` is refused. Plain options and redirections do
        // not count; a quoted or escaped option word does, so `rm $'\x2dr' /etc/nginx` is refused.
        Regex(
            RM_WORD + "(?=[^\\n;&|]*(?<![<>])[ \\t]" + SYSTEM_TARGET + "(?:[/\"'\\s;&|]|\$))" +
                RM_SKIPPED_ARGS + RM_FILE_ARG + RM_SKIPPED_ARGS + RM_FILE_ARG,
            IGNORE_CASE,
        ) to "delete of more than one file inside a system directory (a plain rm of one named file there asks for approval instead)",
        // ~ OR \$HOME OR \${HOME} — IGNORE_CASE handles \$home etc.
        Regex(RM_ARGS + "(~|\\\$HOME|\\\$\\{HOME\\})(/?|/\\*)?" + PATH_END, IGNORE_CASE) to
            "recursive delete of home directory",
        // Format filesystem — anchored at command position so "grep mkfs /var/log" doesn't trip.
        Regex(CMD_POS + "mkfs(\\.[a-z0-9]+)?\\b", IGNORE_CASE) to "format filesystem (mkfs)",
        // Raw block device writes
        Regex("\\bdd\\b[^\\n]*\\bof=/dev/(sd|nvme|hd|mmcblk|vd|xvd)[a-z0-9]*", IGNORE_CASE) to
            "dd to raw block device",
        Regex(">\\s*/dev/(sd|nvme|hd|mmcblk|vd|xvd)[a-z0-9]*\\b", IGNORE_CASE) to
            "redirect to raw block device",
        // Fork bomb
        Regex(":\\(\\)\\s*\\{\\s*:\\s*\\|\\s*:\\s*&\\s*\\}\\s*;\\s*:") to "fork bomb",
        // Kill every process: -1 as a target. Anywhere after the first argument (`kill -9 -1`,
        // `kill -s KILL -1`, `kill -- -1`, `kill 1234 -1`) it means every process; bare `kill -1`
        // stays refused too. Only as the first argument with pids after it (`kill -1 <pid>`) is
        // -1 the signal: SIGHUP to that one process, the usual way to make a service reload, and
        // it runs.
        Regex(
            "\\bkill\\s+(?:-1(?=[ \\t]*(?:\$|[;&|\\n)`\"']))|[^\\s;&|]+(?:[ \\t]+[^\\s;&|]+)*?[ \\t]+-1\\b)",
            IGNORE_CASE,
        ) to "kill all processes",
        // System shutdown / reboot — at command position OR inside a shell-eval `-c "…"`
        Regex(CMD_POS + "(shutdown|reboot|halt|poweroff)\\b", IGNORE_CASE) to "system shutdown/reboot",
        Regex(CMD_POS + "init\\s+[06]\\b", IGNORE_CASE) to "init 0/6 (shutdown/reboot)",
        Regex(CMD_POS + "systemctl\\s+(poweroff|reboot|halt|kexec)\\b", IGNORE_CASE) to "systemctl poweroff/reboot",
        Regex(CMD_POS + "telinit\\s+[06]\\b", IGNORE_CASE) to "telinit 0/6 (shutdown/reboot)",
        // Encoded-payload pipe-to-shell — `base64 -d` / `xxd -r` / hex `printf` whose output
        // is piped straight into a shell. This is how regex-floor circumvention is actually
        // attempted in practice ("echo cm0gLXJmIC8= | base64 -d | sh"). We can't decode the
        // payload, but we can refuse to evaluate the result of a decoder.
        Regex("\\b(base64|xxd)\\s+(?:-[^\\s]*\\s+)*(?:-[dr]|--decode|--reverse)\\b[^|]*\\|\\s*" + INTERPRETER, IGNORE_CASE) to
            "encoded payload piped to shell",
        Regex("\\bprintf\\s+[\"'][^\"']*\\\\x[^\"']*[\"'][^|]*\\|\\s*" + INTERPRETER, IGNORE_CASE) to
            "hex-encoded payload piped to shell",
        // `eval \$(…)` — running the output of an arbitrary subshell as code. The subshell
        // body itself can be anything, by definition opaque to a regex floor.
        Regex("\\beval\\s+\\\$\\(", IGNORE_CASE) to
            "eval of subshell command substitution",
        Regex("\\beval\\s+`", IGNORE_CASE) to
            "eval of subshell command substitution",
    )

    /**
     * Check whether a raw command string matches any hardline pattern.
     * Returns the human-readable reason if blocked, or null if safe.
     * Case-insensitive; the input is lowercased before matching.
     */
    fun checkCommand(command: String?): String? {
        if (command.isNullOrEmpty()) return null
        val normalised = command.lowercase()
        // A backslash at the end of a line continues the command on the next one: `rm /etc/nginx \`
        // then `-rf` on the next line is one rm. The joined form is checked as well as the
        // original, so a pattern that needs the newline still sees it.
        val joined = normalised.replace(LINE_CONTINUATION, " ")
        // Quotes and backslashes change how a word is written, not what runs: `"rm"`, `r''m`,
        // `\rm` and `rm -rf "$HOME"` are the commands the patterns name. Check that reading too.
        val readings = listOf(normalised, joined).distinct()
            .flatMap { listOf(it, it.filterNot { c -> c == '"' || c == '\'' || c == '\\' }) }
        for ((pattern, reason) in PATTERNS) {
            if (readings.any { pattern.containsMatchIn(it) }) return reason
        }
        return null
    }

    /** A backslash-newline line continuation (CRLF too). */
    private val LINE_CONTINUATION = Regex("\\\\\r?\n")

    /**
     * Tool-aware entrypoint: pull whichever arg of [toolName] carries shell content and
     * run it through [checkCommand]. Returns the block reason or null. Tools that don't
     * carry shell content return null trivially (caller's hardline check just no-ops).
     *
     * MCP tools (any name starting with `mcp__`) are checked by walking every string
     * value in the input JSON — we don't know which MCP server's tool we're dealing
     * with or what its arg shape is, but if any string arg matches a hardline pattern
     * the call is refused. This is the floor; a clueful MCP server should also gate
     * its own destructive tools with its own approval.
     */
    fun checkTool(toolName: String, inputJson: String): String? {
        if (inputJson.isBlank()) return null
        val obj = runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(inputJson).jsonObject
        }.getOrNull() ?: return null
        return checkToolParsed(toolName, obj)
    }

    /**
     * Convenience for callers that already have a parsed JsonObject (e.g. tool execution
     * paths). Mirrors [checkTool] but skips the parse step.
     */
    fun checkToolParsed(toolName: String, input: JsonObject): String? {
        return when {
            toolName == "termux_run_command" -> {
                val cmd = input["command"]?.jsonPrimitive?.contentOrNull
                checkCommand(cmd)?.let { return it }
                val exe = input["executable"]?.jsonPrimitive?.contentOrNull
                val args = input["arguments"]?.jsonArray
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    ?.joinToString(" ")
                if (exe != null || args != null) {
                    checkCommand("${exe.orEmpty()} ${args.orEmpty()}")
                } else null
            }
            // Refused before the approval prompt, not only once the tool runs.
            toolName == "termux_session_start" ->
                checkCommand(input["command"]?.jsonPrimitive?.contentOrNull)
            toolName == "termux_session_send" ->
                checkCommand(input["input"]?.jsonPrimitive?.contentOrNull)
            // stdin is a second command channel (command="sh" with the script piped in).
            toolName == "ssh_exec" || toolName == "ssh_exec_saved" ->
                checkCommand(input["command"]?.jsonPrimitive?.contentOrNull)
                    ?: checkCommand(input["stdin"]?.jsonPrimitive?.contentOrNull)
            toolName == "shizuku_exec" ->
                checkCommand(input["command"]?.jsonPrimitive?.contentOrNull)
            // Workspace shell — same shell-shaped deny list, applied to commands run in the
            // workspace's Linux environment. Without this arm the hardline floor silently
            // no-ops for workspace_shell / workspace_run_background.
            toolName == "workspace_shell" || toolName == "workspace_run_background" ->
                checkCommand(input["command"]?.jsonPrimitive?.contentOrNull)
            // Sub-agent dispatch — the spawned LLM gets the parent's full tool surface
            // headlessly, so a `task` / `prompt` containing a literal hardline-blocked
            // command (e.g. `rm -rf /`) shouldn't be authorised even if the parent
            // workflow_create approval was granted. Walk all string args.
            toolName == "subagent_dispatch" -> walkAndCheck(input)
            // MCP-relayed tools: we don't know which server or what arg shape carries shell
            // content, so we recursively scan every string value in the input. False
            // positives are fine — an MCP tool whose legitimate-purpose arg happens to
            // contain a literal `rm -rf /` is too edge-case to design around.
            toolName.startsWith("mcp__") -> walkAndCheck(input)
            // browser_eval_js: runs arbitrary JS in a real WebView with cookies, localStorage,
            // and fetch — completely unlike eval_javascript (sandboxed QuickJS). This is the
            // single highest-trust tool we ship, hence the dedicated HARDLINE arm + the
            // NO_ALWAYS_ALLOW flag in ToolApprovalDefaults. Two checks:
            //   (a) the model could try to chain an OS shell via fetch('http://localhost') /
            //       sendBeacon — defence in depth, reuse the existing shell deny list.
            //   (b) JS-specific exfiltration / privilege patterns (cookie writes, eval,
            //       Function constructor, string-form setTimeout, data: script injection).
            toolName == "browser_eval_js" -> {
                val code = input["code"]?.jsonPrimitive?.contentOrNull.orEmpty()
                checkCommand(code)?.let { return it }
                val matched = JS_HARDLINE_PATTERNS.firstOrNull { (rx, _) -> rx.containsMatchIn(code) }
                matched?.second
            }
            // eval_javascript: no shell to match. JS-side hardline patterns are out of
            // scope because QuickJS in this repo has no DOM / Node / fetch — realistic
            // blast radius is bounded to local CPU. Add JS rules here when the surface
            // grows.
            else -> null
        }
    }

    /**
     * JS-specific hardline patterns for [BrowserToolDefaults.EVAL_JS]. Defence-in-depth
     * against the most common exfiltration / RCE shapes. Conservative — false positives
     * are fine; a model that legitimately needs to write document.cookie can use
     * browser_type on a form field instead.
     */
    private val JS_HARDLINE_PATTERNS: List<Pair<Regex, String>> = listOf(
        // Direct cookie writes. Reads (`document.cookie` on the right of an expression) are
        // not blocked because they're useful for pages that pass auth via cookies.
        Regex("""document\s*\.\s*cookie\s*=""", IGNORE_CASE) to "hardline:js_cookie_write",
        // Dynamic-eval surfaces. eval("...") and new Function("...") let the model construct
        // a payload at fire time that the static guard can't see ahead of time.
        Regex("""\beval\s*\(""", IGNORE_CASE) to "hardline:js_eval",
        Regex("""\bnew\s+Function\s*\(""", IGNORE_CASE) to "hardline:js_function_constructor",
        // setTimeout / setInterval with a STRING first argument is a stealth-eval — the
        // browser parses the string as code at trigger time. Function-literal callbacks
        // (`setTimeout(()=>foo(), 1000)`) are fine and not matched here.
        Regex("""\bsetTimeout\s*\(\s*['"`]""", IGNORE_CASE) to "hardline:js_settimeout_string",
        Regex("""\bsetInterval\s*\(\s*['"`]""", IGNORE_CASE) to "hardline:js_setinterval_string",
        // <script src="data:..."> — data-URI script injection, the canonical SOP-bypass
        // payload. Same pattern works inside template strings inserted via innerHTML.
        Regex("""<script\s+src\s*=\s*['"]?data:""", IGNORE_CASE) to "hardline:js_script_data_uri",
    )

    /**
     * Walk a JSON element recursively. Run [checkCommand] on every string primitive we
     * find. Return the first match's reason, or null if everything is clean.
     */
    private fun walkAndCheck(element: JsonElement): String? {
        when (element) {
            is JsonPrimitive -> {
                if (element.isString) {
                    return checkCommand(element.contentOrNull)
                }
            }
            is JsonObject -> {
                for ((_, v) in element) {
                    val r = walkAndCheck(v)
                    if (r != null) return r
                }
            }
            is JsonArray -> {
                for (v in element) {
                    val r = walkAndCheck(v)
                    if (r != null) return r
                }
            }
        }
        return null
    }
}
