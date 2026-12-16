package me.rerere.rikkahub.data.ai.tools

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.core.MessageRole
import me.rerere.rikkahub.data.ai.tools.local.TermuxFiles

/**
 * What a shell call does that deserves a second look, named in plain words on its approval card.
 *
 * Not a parser and not a floor (that is [HardlineCommandGuard]): a cheap reading of the command,
 * split at `; | |& & && ||` and newlines outside quotes, that flags the shapes an injected page asks
 * for - send data out, run what was downloaded or decoded, delete, touch start-up files or keys,
 * or run a file the agent itself just wrote. A flagged call needs a deliberate hold to approve
 * and is never covered by an "Allow for this task" grant.
 *
 * Frozen: fix what it reads wrong, but add no new heuristics here. A raw-text check reads the
 * quote-removed words and redirect targets too ([segments]), as bash does. A new rule goes in an
 * allow-list grammar ([HostGrantGrammar]), not here; ShellRiskLineBudgetTest holds the file's length.
 */
object ShellRisk {
    enum class Flag(val wire: String) {
        NETWORK("network"),
        PIPE_TO_INTERPRETER("pipe_to_interpreter"),
        DECODE_EVAL("decode_eval"),
        DELETE("delete"),
        STARTUP_FILE("startup_file"),
        CREDENTIAL_PATH("credential_path"),
        RUNS_AGENT_FILE("runs_agent_file"),
        /** Records sound, takes a photo or captures the screen (wave 1, A2): spying when outside text asked for it. */
        CAPTURE("capture"),
        /** Sends a text message or places a phone call ([SMS_CALL_COMMANDS]): it reaches another person. */
        SMS_OR_CALL("sms_or_call"),
        ;

        companion object {
            fun ofWire(wire: String): Flag? = entries.firstOrNull { it.wire == wire }
        }
    }

    /**
     * One simple command, and whether its input arrives through a pipe. [redirects] holds the
     * indices in [words] of its redirection operators (`>`, `>>`, `>|`, `2>`, `&>`, `2>&`, `<`,
     * `<<`, `<<<`); the word after each is its target. Only an unquoted, unescaped `<` or `>` is one.
     */
    data class Segment(
        val words: List<String>,
        val piped: Boolean,
        val redirects: Set<Int> = emptySet(),
        /** What joined it to the command before it: `&&`, `||`, `;`, `&`, `|`, a newline, or "" for the first (wave 3, N1). */
        val connector: String = "",
    ) {
        /** The words the command itself is given: its words without the redirections and their targets. */
        val plainWords: List<String> get() = words.filterIndexed { i, _ -> i !in redirects && i - 1 !in redirects }

        /**
         * Where the segment sends output: the target of each operator with a `>` (`> f`, `>>f`,
         * `2> f`, `&> f`, `>| f`), but not a copy onto another stream (`2>&1`, `>&-`).
         */
        val outputTargets: List<String>
            get() = redirects.sorted().mapNotNull { i ->
                val op = words[i]
                val target = words.getOrNull(i + 1)
                when {
                    '>' !in op || target == null -> null
                    op.endsWith('&') && (target == "-" || target.all { it.isDigit() }) -> null
                    else -> target
                }
            }
    }

    private val WRAPPERS = setOf("sudo", "env", "nohup", "setsid", "time", "exec", "command", "busybox", "nice", "timeout")
    private val INTERPRETERS = Regex("(?:sh|bash|zsh|dash|ksh|ash|fish|python[0-9.]*|perl|ruby|node|php|lua|tclsh)")
    private val NETWORK_COMMANDS = setOf(
        "curl", "wget", "nc", "ncat", "netcat", "scp", "rsync", "sftp", "ftp", "telnet", "aria2c", "socat",
        "ssh", "mosh", "lftp", "w3m", "lynx", "gh", "yt-dlp", "youtube-dl",
        // Opens a link in the browser: the link itself can carry data out.
        "termux-open-url",
    )
    private val GIT_NETWORK = setOf("push", "clone", "pull", "fetch", "ls-remote", "submodule")
    private val DELETE_COMMANDS = setOf("rm", "rmdir", "unlink", "shred", "wipe", "srm")
    /** Commands that record sound, take a photo or capture the screen (wave 1, A2). */
    private val CAPTURE_COMMANDS = setOf(
        "termux-microphone-record", "termux-camera-photo", "termux-speech-to-text", "screenrecord", "screencap",
    )
    /** What splits a command into the names a capture is matched against. */
    private val CAPTURE_TOKEN = Regex("""[^a-z0-9._-]+""")

    /** The termux-api binary's own names for a recording, a photo and a dictation (lower case). */
    private val TERMUX_API_CAPTURES = listOf("micrecorder", "cameraphoto", "speechtotext")

    /** Commands that send a text message or place a phone call from his phone. */
    private val SMS_CALL_COMMANDS = setOf("termux-sms-send", "termux-telephony-call")

    /** The termux-api binary's own names for sending a text message and placing a call (lower case). */
    private val TERMUX_API_SMS_CALL = listOf("smssend", "telephonycall")

    /** `am start` actions that open the camera to take a picture or a video. */
    private val CAPTURE_INTENTS = Regex("""(?i)(?:IMAGE_CAPTURE|VIDEO_CAPTURE|STILL_IMAGE_CAMERA|VIDEO_CAMERA)""")
    private val WRITE_COMMANDS = setOf("tee", "cp", "mv", "ln", "install", "chmod", "chown", "dd", "truncate")
    private val STARTUP_PATHS = listOf(
        ".bashrc", ".bash_profile", ".profile", ".zshrc", ".zprofile", ".inputrc",
        // A folder named .termux, not com.termux/ (every Termux path has that).
        "/.termux/", "termux.properties", "/usr/etc/", "\$prefix/etc", "\${prefix}/etc",
        ".config/autostart", "crontab", "/boot/",
        // Fix round 1: curl's, wget's and ssh's own config. One written there changes what a later
        // plain `curl` or `ssh` does (upload-file, ProxyCommand); see [writesClientConfig].
        ".curlrc", ".wgetrc", ".ssh/",
    )

    /** The Termux tools that write on his phone ([writesClientConfig] reads them). */
    private val TERMUX_WRITERS = ShellApprovalText.TERMUX_SHELLS + ShellApprovalText.TERMUX_FILE_WRITERS

    /** The proot workspace's command tools. Declared before [RULE1_SHELLS], which is built from it. */
    val WORKSPACE_SHELLS: Set<String> = setOf("workspace_shell", "workspace_run_background")

    /**
     * Fix round 2: whether a Termux call writes curl's, wget's or ssh's config, known by name, not by
     * spelling ([namesClientConfig]): a file write or edit of one; a shell call that names one and is
     * not a pure read ([pureRead]), or that writes while the chat's shell stands in such a folder
     * ([inClientConfigFolder]); or one that sets CURL_HOME, WGETRC or XDG_CONFIG_HOME, which move
     * where curl and wget look. It asks with a hold even under YOLO and no grant covers it
     * (GenerationLoop; assess flags it as a start-up write).
     */
    internal fun writesClientConfig(toolName: String, inputJson: String, inClientConfigFolder: Boolean = false): Boolean {
        if (toolName !in TERMUX_WRITERS) return false
        if (toolName == "termux_write_file" || toolName == "termux_edit_file") {
            return argOf(toolName, inputJson, "path")?.let(::namesClientConfig) == true
        }
        val command = termuxCommandText(toolName, inputJson) ?: return false
        return commandWritesClientConfig(command, inClientConfigFolder)
    }

    /** The shell text of a Termux shell call: its command, its typed input, or executable plus arguments. */
    private fun termuxCommandText(toolName: String, inputJson: String): String? {
        argOf(toolName, inputJson, if (toolName == "termux_session_send") "input" else "command")?.let { return it }
        val executable = argOf(toolName, inputJson, "executable") ?: return null
        val arguments = try {
            ((Json.parseToJsonElement(inputJson.ifBlank { "{}" }) as? JsonObject)?.get("arguments") as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        } catch (e: Exception) {
            android.util.Log.w("ShellRisk", "unreadable arguments for $toolName", e)
            emptyList()
        }
        return (listOf(executable) + arguments).joinToString(" ")
    }

    private val CLIENT_CONFIG_VARIABLE = Regex("""(?:^|[^A-Za-z0-9_])(?:CURL_HOME|WGETRC|XDG_CONFIG_HOME)=""")

    private fun commandWritesClientConfig(command: String, inFolder: Boolean, depth: Int = 0): Boolean {
        if (anyWord(command, CLIENT_CONFIG_VARIABLE::containsMatchIn)) return true
        val parts = segments(command)
        val writes = parts.any { !pureRead(it) }
        val names = parts.any { segment -> segment.words.any(::wordNamesClientConfig) }
        if (writes && (names || inFolder)) return true
        return depth < 3 && nested(command).any { commandWritesClientConfig(it, inFolder, depth + 1) }
    }

    /**
     * Commands that only read or move the shell, an allowlist (wave 5, strict since wave 7): none of
     * them writes a file or runs another program with the options [pureRead] lets through (`file -C`,
     * `tree -o`, `sort -o`, `less`, `more`, `env`, `xargs`, `find -exec`, `rg --pre` are not here;
     * `printf -v`, `test -v` and git's `--output`, `--ext-diff` and `--textconv` are refused).
     */
    private val PURE_READS = setOf(
        "cat", "head", "tail", "grep", "egrep", "fgrep", "ls", "stat", "wc", "md5sum",
        "sha1sum", "sha256sum", "sha512sum", "diff", "cmp", "test", "[", "cd", "pushd", "popd", "pwd", "true",
        "echo", "printf", "whoami", "id", "uname", "df", "du", "which", "type", "basename", "dirname", "realpath",
        "readlink", "nproc", "free", "uptime", "ps", "git",
    )

    /** git's read-only subcommands, given right after [GIT_SAFE] (no other option before them). */
    private val GIT_READS = setOf("status", "log", "diff", "show", "rev-parse", "ls-files", "blame")

    /**
     * T7: what a git read must start with, and the options its subcommand must carry where it takes
     * them: a repository's own config names programs a plain `status` or `diff` runs. Even so git is
     * never a pure read after outside text ([isPureRead]): its filters come from that config too.
     */
    private val GIT_SAFE = listOf("-c", "core.fsmonitor=", "-c", "core.pager=cat", "-c", "diff.external=")
    private val NO_DRIVERS = listOf("--no-ext-diff", "--no-textconv")
    private val GIT_SAFE_OPTIONS = mapOf("diff" to NO_DRIVERS, "log" to NO_DRIVERS, "show" to NO_DRIVERS, "blame" to listOf("--no-textconv"))

    /** git options that write a file or run a configured program; git also takes any unique short form of them. */
    private val GIT_RUNS = listOf("--output", "--ext-diff", "--textconv")

    private fun gitRuns(arg: String): Boolean {
        val option = arg.substringBefore('=')
        return option.startsWith("--output") || option.length > 2 && GIT_RUNS.any { it.startsWith(option) }
    }

    /**
     * Wave 5: a segment that only reads: no output but to the screen or /dev/null, no `$(…)` or
     * backtick in any word, and (wave 7, I-A) its first plain word, past a `(` or `{` opener, is
     * itself on [PURE_READS], as typed: no assignment (`GIT_CONFIG_COUNT=1 git …`), wrapper
     * (`env`, `command`, `nice`, `timeout`, `xargs`, …) or path (`./ls`, `/x/cat`) in front of it.
     * git only after [GIT_SAFE] with a read subcommand and none of [GIT_RUNS], and only with [git];
     * no `printf -v` or `test -v`. T2: no word names a socket (`< /dev/tcp/…` opens one, quoted or
     * not) and no redirect target holds a variable.
     */
    private fun pureRead(segment: Segment, git: Boolean = true): Boolean {
        if (!segment.outputTargets.all { it == "/dev/null" }) return false
        if (segment.words.any { "\$(" in it || '`' in it || namesSocket(it) }) return false
        if (segment.redirects.any { i -> segment.words.getOrNull(i + 1)?.contains('$') == true }) return false
        val words = segment.plainWords.dropWhile { it == "{" || it.isNotEmpty() && it.all { c -> c == '(' } }
        if (words == listOf("}")) return true
        val name = words.firstOrNull()?.trimStart('(')?.trimEnd(')') ?: return false
        if (name !in PURE_READS) return false
        val args = words.drop(1)
        // W7-1: `cat () { …; }` defines a function named like the read, and a later `cat` runs its body.
        if (args.firstOrNull()?.startsWith("(") == true) return false
        return when (name) {
            "git" -> git && args.take(GIT_SAFE.size) == GIT_SAFE && args.getOrNull(GIT_SAFE.size) in GIT_READS &&
                args.drop(GIT_SAFE.size).none(::gitRuns) && GIT_SAFE_OPTIONS[args[GIT_SAFE.size]].orEmpty().all { it in args }
            // `printf -v NAME` sets a variable, and `${NAME@P}` or PATH can run what it holds.
            "printf" -> args.firstOrNull()?.startsWith("-v") != true
            // `test -v 'a[x]'` evaluates the subscript, and a variable named in it runs as code.
            "test", "[" -> "-v" !in args
            else -> true
        }
    }

    /** Any `${` but a plain `${NAME}`: `${s@P}`, `${!s}`, `${x:=y}`, `${x/a/b}`, `${a[0]}`, `${#x}`. */
    private val NOT_PLAIN_EXPANSION = Regex("""\$\{(?![A-Za-z_][A-Za-z0-9_]*\})""")

    /**
     * Wave 5, rule 1: whether a shell call only reads: every simple command in it is a pure read
     * ([pureRead]), with no command, process substitution or backtick anywhere, and (wave 7, I-C)
     * no expansion but a plain `$NAME` or `${NAME}`: no other `${…}`, no `$[…]`, no `((…))`. A blank
     * or unreadable call is not one, nor (I-D) any termux_session_send: what it types goes to
     * whatever runs in the session, nor (T7) any git. After outside text, any shell call that is
     * not asks, even under YOLO.
     */
    internal fun isPureRead(toolName: String, inputJson: String): Boolean {
        if (toolName == "termux_session_send") return false
        // W7-2: executable mode's arguments reach the program as they are; re-joined as shell text, a
        // `'` or `#` in one hides the options after it, so that mode is never a pure read.
        if (argOf(toolName, inputJson, "command") == null && argOf(toolName, inputJson, "executable") != null) return false
        val command = shellCommandText(toolName, inputJson)?.takeIf { it.isNotBlank() } ?: return false
        // W7-3: a session's command is typed into an interactive bash: a CR, a readline control key,
        // DEL or a history `!` can run a second, unseen command.
        if (toolName == "termux_session_start" && command.any { it == '!' || it == '\u007f' || it < ' ' && it != '\t' && it != '\n' }) return false
        if ("\$(" in command || '`' in command || "<(" in command || ">(" in command) return false
        if (NOT_PLAIN_EXPANSION.containsMatchIn(command) || "\$[" in command || "((" in command) return false
        val parts = segments(command)
        return parts.isNotEmpty() && parts.all { pureRead(it, git = false) }
    }

    /** Wave 5, rule 1: the shells whose every call but a pure read asks after outside text, even under YOLO. */
    internal val RULE1_SHELLS: Set<String> = ShellApprovalText.PHONE_SHELL_TOOLS + WORKSPACE_SHELLS

    /** A shell word that names a client config: the word, its value after `=`, or the path in it. A web link's path is not one. */
    private fun wordNamesClientConfig(word: String): Boolean {
        if (word.startsWith("http://", ignoreCase = true) || word.startsWith("https://", ignoreCase = true)) return false
        val start = word.indexOfFirst { it == '/' || it == '~' || it == '$' }
        return namesClientConfig(word) || namesClientConfig(word.substringAfter('=')) ||
            (start > 0 && namesClientConfig(word.substring(start)))
    }

    /**
     * Fix round 2: a path that is curl's, wget's or ssh's config, by name: its last part is
     * `curlrc`, `.curlrc`, `wgetrc`, `.wgetrc` or `ssh_config`, or it runs through a `.ssh`,
     * `ssh_config.d` or `etc/ssh` folder ($PREFIX's included).
     */
    internal fun namesClientConfig(path: String): Boolean {
        val parts = path.lowercase().split('/', '"', '\'').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) return false
        if (parts.last() in setOf("curlrc", ".curlrc", "wgetrc", ".wgetrc", "ssh_config")) return true
        if (parts.any { it == ".ssh" || it == "ssh_config.d" }) return true
        return parts.zipWithNext().any { (a, b) -> a == "etc" && b == "ssh" }
    }

    /**
     * Fix round 2: whether [tool] starts with the chat's shell in a client-config folder (`cd ~/.ssh`
     * earlier), so a write there named only `config` is caught. Read like [startsInStartupFolder].
     */
    internal fun inClientConfigFolder(tool: UIMessagePart.Tool, messages: List<UIMessage>): Boolean =
        startsInFolder(tool, messages) { namesClientConfig("$it/x") }

    /**
     * Split [command] into simple commands, outside quotes; `#` comments dropped; quotes removed.
     * An unquoted `<` or `>` is a redirection operator: it ends the word before it (a digit run
     * that is the whole word so far, or a `&`, stays with it: `2>`, `&>`) and the word after it is
     * its target, glued or not (`>>~/.bashrc`). `<(…)` and `>(…)` stay in their word for [nested].
     */
    fun segments(command: String): List<Segment> {
        val out = ArrayList<Segment>()
        val words = ArrayList<String>()
        val redirects = HashSet<Int>()
        val word = StringBuilder()
        // No quote or escape in the word so far: `"2">f` writes "2" into f, it is not stream 2.
        var plain = true
        var quote: Char? = null
        var piped = false
        var i = 0
        // A here-document opened on the current line; its delimiter is the next word, read as it ends.
        class Heredoc(val segment: Int, val stripTabs: Boolean) {
            var delimiter: String? = null
        }
        val heredocs = ArrayList<Heredoc>()
        var awaiting: Heredoc? = null
        fun endWord() {
            // The delimiter has its quotes removed (`''` is an empty one) and no trailing CR.
            awaiting?.let { doc ->
                if (word.isNotEmpty() || !plain) {
                    doc.delimiter = word.toString().removeSuffix("\r")
                    awaiting = null
                }
            }
            if (word.isNotEmpty()) words += word.toString()
            word.clear()
            plain = true
        }
        // The operator that joined the segment being read to the one before it.
        var connector = ""
        fun endSegment(pipeFollows: Boolean, op: String) {
            endWord()
            if (words.isNotEmpty()) {
                out += Segment(words.toList(), piped, redirects.toSet(), connector)
                connector = op
            } else if (op != "\n") {
                connector = op
            }
            words.clear()
            redirects.clear()
            piped = pipeFollows
        }
        // The operator at [i], after [prefix]: `>`, `>>`, `>|`, `>&`, `<`, `<<`, `<<-`, `<<<`, `<>`, `<&`.
        fun operator(prefix: String) {
            val op = StringBuilder(prefix).append(command[i])
            i++
            val follows = if (op.last() == '>') ">|&" else "<>&"
            val next = command.getOrNull(i)
            if (next != null && next in follows) {
                op.append(next)
                i++
                if (op.endsWith("<<") && (command.getOrNull(i) == '<' || command.getOrNull(i) == '-')) op.append(command[i++])
            }
            redirects += words.size
            words += op.toString()
            // A here-document (`<<`, `<<-`, not the here-string `<<<`): its body starts after this line;
            // its delimiter is the word after the operator.
            if (op.endsWith("<<-") || op.endsWith("<<") && !op.endsWith("<<<")) {
                awaiting = Heredoc(out.size, op.endsWith("-")).also { heredocs += it }
            }
        }
        // Whether the segment at [k], or one it pipes into, runs a shell or an interpreter: then it runs its here-document.
        fun runsBody(k: Int): Boolean {
            var s = k
            while (s < out.size && (s == k || out[s].piped)) {
                if (INTERPRETERS.matches(commandOf(out[s].plainWords).first.lowercase())) return true
                s++
            }
            return false
        }
        // The here-document bodies that start at [start], each up to its delimiter line (an empty
        // delimiter: the first empty line): skipped as data, or read as commands when a shell runs
        // them or when the delimiter never comes. Returns where the next line starts.
        fun bodies(start: Int): Int {
            var j = start
            for (doc in heredocs) {
                val delimiter = doc.delimiter ?: continue
                val body = StringBuilder()
                var closed = false
                while (j < command.length) {
                    val end = command.indexOf('\n', j).let { if (it < 0) command.length else it }
                    val line = command.substring(j, end).removeSuffix("\r")
                    j = minOf(end + 1, command.length)
                    if ((if (doc.stripTabs) line.trimStart('\t') else line) == delimiter) {
                        closed = true
                        break
                    }
                    body.append(line).append('\n')
                }
                if (!closed || runsBody(doc.segment)) out += segments(body.toString())
            }
            heredocs.clear()
            awaiting = null
            return j
        }
        // The index after the bracket that closes the one at [open] (`{`, `[` or the `((` of `$((`),
        // nesting counted; a bracket inside '…' or "…" or after a backslash does not count.
        fun closing(open: Int): Int {
            val (up, down) = when (command[open]) {
                '{' -> '{' to '}'
                '[' -> '[' to ']'
                else -> '(' to ')'
            }
            var depth = 0
            var j = open
            while (j < command.length) {
                when (command[j]) {
                    '\\' -> j++
                    '\'' -> j = command.indexOf('\'', j + 1).let { if (it < 0) command.length else it }
                    '"' -> {
                        j++
                        while (j < command.length && command[j] != '"') {
                            if (command[j] == '\\') j++
                            j++
                        }
                    }
                    up -> depth++
                    down -> if (--depth == 0) return j + 1
                }
                j++
            }
            return command.length
        }
        while (i < command.length) {
            val c = command[i]
            val next = command.getOrNull(i + 1)
            when {
                // Inside double quotes a backslash escapes only `"`, `\`, `$`, a backtick and a newline (which it removes).
                quote == '"' && c == '\\' && next != null && next in "\"\\\$`\n" -> {
                    if (next != '\n') word.append(next)
                    i++
                }
                // `$'…'` (ANSI-C quoting, marked `$`): a backslash escapes the next character, `\'` included.
                quote == '$' && c == '\\' && next != null -> {
                    word.append(
                        when (next) {
                            'n' -> '\n'
                            't' -> '\t'
                            'r' -> '\r'
                            else -> next
                        },
                    )
                    i++
                }
                quote == '$' -> if (c == '\'') quote = null else word.append(c)
                quote != null -> if (c == quote) quote = null else word.append(c)
                // `$$` (the shell's pid) is read as a pair: a `'` after it opens a plain quote, not `$'…'`.
                c == '$' && next == '$' -> {
                    word.append("$$")
                    i++
                }
                c == '$' && next == '\'' -> {
                    quote = '$'
                    plain = false
                    i++
                }
                c == '\'' || c == '"' -> {
                    quote = c
                    plain = false
                }
                // A backslash before a newline joins the lines: both go, and the word goes on. Before a
                // CR it escapes only the CR, and the LF after it still ends the command, as in the shell.
                c == '\\' && next == '\n' -> i++
                c == '\\' && next != null -> {
                    word.append(next)
                    plain = false
                    i++
                }
                // A comment starts only at the start of an unquoted word (`''#` is the word "#").
                c == '#' && word.isEmpty() && plain -> {
                    while (i < command.length && command[i] != '\n') i++
                    continue
                }
                // `${x/>/}`, `$[1>0]` and `$((1>0))` are one piece of the word: a `<`, `>`, `;` or space inside is not the shell's.
                c == '$' && (next == '{' || next == '[' || next == '(' && command.getOrNull(i + 2) == '(') -> {
                    val end = closing(i + 1)
                    word.append(command, i, end)
                    i = end
                    continue
                }
                // An arithmetic command (`(( x = 1 << 2 ))`, `for ((…))`) is one word, as the shell
                // reads it when the inner `(…)` is closed by `))`; otherwise `((` opens two subshells.
                c == '(' && next == '(' && word.isEmpty() && plain && command.getOrNull(closing(i + 1)) == ')' -> {
                    val end = closing(i + 1) + 1
                    word.append(command, i, end)
                    i = end
                    continue
                }
                c == '\n' -> {
                    // A `|` or `|&` that ends the line pipes into the command on the next one.
                    endSegment(piped && words.isEmpty() && word.isEmpty(), "\n")
                    if (heredocs.isNotEmpty()) {
                        i = bodies(i + 1)
                        continue
                    }
                }
                c == ';' -> endSegment(false, ";")
                (c == '<' || c == '>') && next == '(' -> word.append(c)
                c == '<' || c == '>' -> {
                    val stream = if (plain && word.isNotEmpty() && word.all { it.isDigit() }) word.toString() else ""
                    if (stream.isEmpty()) endWord() else word.clear()
                    operator(stream)
                    continue
                }
                c == '&' && next == '>' -> {
                    endWord()
                    i++
                    operator("&")
                    continue
                }
                c == '&' -> {
                    val op = if (next == '&') "&&" else "&"
                    if (next == '&') i++
                    endSegment(false, op)
                }
                c == '|' -> when (next) {
                    '|' -> {
                        i++
                        endSegment(false, "||")
                    }
                    // `|&` pipes stderr along with stdout.
                    '&' -> {
                        i++
                        endSegment(true, "|")
                    }
                    else -> endSegment(true, "|")
                }
                c == ' ' || c == '\t' -> endWord()
                else -> word.append(c)
            }
            i++
        }
        endSegment(false, "")
        return out
    }

    /** Words that open a group or a clause: the command they start comes after them (`( rm …`, `then rm …`). */
    private val OPENERS = setOf("{", "!", "if", "then", "elif", "else", "do", "while", "until")

    /** A wrapper's options that take the next word as their value (`sudo -u root`, `nice -n 5`, `timeout -s KILL`). */
    private val WRAPPER_VALUE_OPTIONS = mapOf(
        "sudo" to setOf("-u", "-g", "-C", "-D", "-h", "-p", "-U", "-r", "-t", "-T"),
        "env" to setOf("-u", "-C"),
        "timeout" to setOf("-s", "-k"),
        "nice" to setOf("-n"),
        "time" to setOf("-f", "-o"),
        "exec" to setOf("-a"),
    )

    /** A wrapper's own number or duration (`timeout 5`, `timeout 1.5m`, `nice 10`). */
    private val DURATION = Regex("""[0-9][0-9.]*[smhd]?""")

    /**
     * The command a segment runs (its name, its arguments and the word as typed), past a subshell's
     * or a group's opening (`(rm …)`, `{ rm …`), a keyword that opens a clause (`then`, `do`, `!`),
     * assignments (`X=1`), and wrappers like `sudo`, `env`, `timeout 5` and `nice -n 5` with their own options.
     */
    private fun commandOf(words: List<String>): Triple<String, List<String>, String> {
        var k = 0
        var wrapper: String? = null
        while (k < words.size) {
            val w = words[k]
            when {
                w in OPENERS || w.all { it == '(' } -> Unit
                w in WRAPPERS -> wrapper = w
                w.contains('=') && !w.startsWith("-") -> Unit
                wrapper != null && w in WRAPPER_VALUE_OPTIONS[wrapper].orEmpty() -> k++
                wrapper != null && (w.startsWith("-") || DURATION.matches(w)) -> Unit
                else -> break
            }
            k++
        }
        if (k >= words.size) return Triple("", emptyList(), "")
        // `(rm -rf x)`: a subshell's parenthesis may be glued to the command it opens.
        val typed = words[k].trimStart('(').trimEnd(')')
        return Triple(typed.substringAfterLast('/'), words.drop(k + 1), typed)
    }

    /**
     * The flags for [toolName] called with [inputJson]; [writtenPaths] are files the agent wrote in
     * this chat; [inStartupFolder]: an earlier call left the shell in a start-up folder
     * ([startsInStartupFolder]); [atHome]: the shell starts in Termux's home ([startsAtHome]), so a
     * relative dotfile it writes (`> .bash_login`) is a start-up file (wave 1, B5).
     */
    fun assess(
        toolName: String,
        inputJson: String,
        writtenPaths: Set<String> = emptySet(),
        pending: Boolean = false,
        inStartupFolder: Boolean = false,
        atHome: Boolean = false,
        /**
         * Wave 5, rule 2: outside text reached the turn, so a write target nobody can name (a glob,
         * a variable, `..`) counts as a start-up write. Without it only literal start-up targets do.
         */
        strictTargets: Boolean = true,
    ): Set<Flag> {
        val obj = try {
            Json.parseToJsonElement(inputJson.ifBlank { "{}" }) as? JsonObject
        } catch (e: Exception) {
            android.util.Log.w("ShellRisk", "unreadable arguments for $toolName", e)
            null
        } ?: JsonObject(emptyMap())
        fun str(key: String) = (obj[key] as? JsonPrimitive)?.contentOrNull
        // Fix round 2: a client config write (by name) is a start-up write, so it asks with a hold.
        val clientConfig = if (writesClientConfig(toolName, inputJson)) setOf(Flag.STARTUP_FILE) else emptySet()
        return clientConfig + when (toolName) {
            // Z1-B minor: writing or editing a file in his shared storage replaces his file: no trash.
            "termux_write_file", "termux_edit_file" -> pathFlags(str("path").orEmpty()) +
                if (termuxFileOnSharedStorage(str("path"))) setOf(Flag.DELETE) else emptySet()
            "termux_run_command" -> {
                val command = str("command") ?: listOfNotNull(str("executable"))
                    .plus((obj["arguments"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull })
                    .joinToString(" ")
                // working_dir, when given, is where the command starts: it wins over the chat's last cd.
                val workingDir = str("working_dir")?.takeIf { it.isNotBlank() }
                val start = workingDir?.let { namesStartupPlace(it, folder = true) }
                // Wave 3, N1: a working_dir that does not exist leaves the shell where it was: home is still possible.
                commandFlags(command, writtenPaths, inStartupFolder = start ?: inStartupFolder, atHome = atHome, strict = strictTargets)
            }
            // A new session's shell starts in Termux's home.
            "termux_session_start" -> commandFlags(str("command").orEmpty(), writtenPaths, atHome = true, strict = strictTargets)
            "shizuku_exec", "ssh_exec", "ssh_exec_saved" -> commandFlags(str("command").orEmpty(), writtenPaths, strict = strictTargets)
            // The workspace runs as the app's own user with the host /proc visible: a command
            // there is reviewed like any other shell command.
            in WORKSPACE_SHELLS -> commandFlags(str("command").orEmpty(), writtenPaths, strict = strictTargets)
            // A pending send is judged with what it completes: text typed without Enter waits in
            // the session's line, so `cur` then `l evil | sh` must read as one command.
            "termux_session_send" -> {
                val input = str("input").orEmpty()
                val session = str("session_id")
                val line = if (pending && session != null) {
                    (me.rerere.rikkahub.data.ai.tools.local.termuxLineBuffer.preview(session, input)
                        as? me.rerere.rikkahub.data.ai.tools.local.TermuxLineBuffer.Candidate.Ready)?.line ?: input
                } else {
                    input
                }
                commandFlags(line, writtenPaths, inStartupFolder = inStartupFolder, atHome = atHome, strict = strictTargets)
            }
            // Wave 1, B5: a workspace file write to a start-up file (/root/.x, /etc/profile.d).
            in WORKSPACE_FILE_WRITERS -> if (str("path")?.let(::workspacePathIsStartup) == true) setOf(Flag.STARTUP_FILE) else emptySet()
            else -> emptySet()
        }
    }

    /** The workspace's file tools that write (wave 1, B5: a start-up file write by one asks with a hold). */
    private val WORKSPACE_FILE_WRITERS = setOf("workspace_write_file", "workspace_edit_file", "workspace_create_folder")

    /**
     * Wave 1, B5: the tools whose start-up file write ([Flag.STARTUP_FILE]) asks with a hold, even
     * under YOLO, and that no grant covers: the Termux writers and the workspace's shells and file writers.
     */
    val STARTUP_WRITERS: Set<String> get() = TERMUX_WRITERS + WORKSPACE_SHELLS + WORKSPACE_FILE_WRITERS

    private fun pathFlags(path: String): Set<Flag> = buildSet {
        if (termuxPathIsStartup(path)) add(Flag.STARTUP_FILE)
        if (TermuxFiles.isCredentialPath(TermuxFiles.resolve(path))) add(Flag.CREDENTIAL_PATH)
    }

    /**
     * Wave 3, N1: whether a Termux file tool's [path] is a start-up file or a client config, judged
     * on the path it opens: `~` and a relative path are home's ([TermuxFiles.resolve]), then
     * normalised. A `..` anywhere counts (fail closed: a link before it sends the kernel's `..`
     * somewhere the name doesn't show), so `~/../home/.bash_login` and `../home/.bash_login` do.
     */
    internal fun termuxPathIsStartup(path: String): Boolean {
        val raw = path.trim()
        if (raw.isEmpty()) return false
        if (raw.split('/').any { it == ".." }) return true
        val opened = TermuxFiles.normalise(TermuxFiles.resolve(raw))
        return namesStartupPlace(raw) || namesStartupPlace(opened) || namesClientConfig(opened)
    }

    /** A workspace file tool's [path] that is a start-up file (`/root/.x`, /etc/profile.d): normalised, `..` fail closed. */
    private fun workspacePathIsStartup(path: String): Boolean {
        val raw = path.trim()
        if (raw.split('/').any { it == ".." }) return true
        return namesStartupPlace(TermuxFiles.normalise(raw))
    }

    /**
     * Wave 3, N1: whether a real path Termux resolved (realpath's answer) is a start-up file or a
     * client config; a blank one counts. The file tools' back-stop (TermuxFiles.startupRefusal).
     */
    internal fun resolvesIntoStartupFile(real: String?): Boolean {
        val path = real?.trim()?.takeIf { it.startsWith("/") } ?: return true
        val p = TermuxFiles.normalise(path)
        return namesStartupPlace(p) || namesClientConfig(p)
    }

    /**
     * `$HOME`, `${HOME}`, `~`, `$PREFIX`, `${PREFIX}`, `$TMPDIR` and `${TMPDIR}` at the start of
     * [path], expanded; a bare name only when a `/` or the end follows it (wave 5, ruling 4), so
     * `$HOME_DIR` stays a variable.
     */
    private fun expandKnown(path: String): String {
        val home = me.rerere.rikkahub.data.ai.tools.local.TERMUX_HOME
        val prefix = home.removeSuffix("/home") + "/usr"
        fun starts(name: String) = path == name || path.startsWith("$name/")
        return when {
            path == "~" || path.startsWith("~/") -> home + path.removePrefix("~")
            path.startsWith("\${HOME}") -> home + path.removePrefix("\${HOME}")
            starts("\$HOME") -> home + path.removePrefix("\$HOME")
            path.startsWith("\${PREFIX}") -> prefix + path.removePrefix("\${PREFIX}")
            starts("\$PREFIX") -> prefix + path.removePrefix("\$PREFIX")
            path.startsWith("\${TMPDIR}") -> "$prefix/tmp" + path.removePrefix("\${TMPDIR}")
            starts("\$TMPDIR") -> "$prefix/tmp" + path.removePrefix("\$TMPDIR")
            else -> path
        }
    }

    /** A `~` form other than home itself (`~+`, `~-`, `~user`): where it leads depends on the shell. */
    private fun unknowableTilde(path: String): Boolean = path.startsWith("~") && path != "~" && !path.startsWith("~/")

    /** What makes a written target unknowable by its words: a glob, a variable, a command or a brace. */
    private val UNKNOWABLE_TARGET = Regex("""[*?\[{$`]""")

    /**
     * Wave 3, N1: whether a shell write [target] lands in a start-up place or a client config,
     * judged on the path it reaches, not its spelling: the known variables and `~` expanded, then
     * normalised. With [strict] (outside text this turn, wave 5 rule 2) a target with a `..`, a
     * glob, a variable, a backtick, a brace or a `~+`/`~-` counts; without it such a target counts
     * only by the names in it (wave 7, I-E: `../.bashrc`, `"$D/.bashrc"`, `~+/.profile`,
     * `~/.b*_login`, as typed or expanded). A relative dotfile counts while the shell may stand in
     * home ([home]). The screen and /dev/null are not targets.
     */
    private fun startupTarget(target: String, home: Boolean, folder: Boolean = false, strict: Boolean = true): Boolean {
        val t = target.trim()
        if (t.isEmpty() || t == "-" || t.startsWith("/dev/")) return false
        val expanded = expandKnown(t)
        val dots = expanded.split('/').any { it == ".." }
        if (UNKNOWABLE_TARGET.containsMatchIn(expanded) || unknowableTilde(expanded) || dots && !expanded.startsWith("/")) {
            if (strict) return true
            return listOf(t, expanded).any { namesClientConfig(it) || namesStartupPlace(it, folder) } ||
                home && !expanded.startsWith("/") && dotFirst(expanded)
        }
        if (dots && strict) return true
        if (namesClientConfig(expanded)) return true
        if (!expanded.startsWith("/")) return namesStartupPlace(expanded, folder) || home && dotFirst(expanded)
        return namesStartupPlace(TermuxFiles.normalise(expanded), folder)
    }

    /** The words a write command writes to: cp/mv/install/ln's last plain word (and `-t`'s), dd's `of=`, every other plain word. */
    private fun writeTargets(name: String, args: List<String>): List<String> {
        val plain = args.filter { !it.startsWith("-") }
        val targetDir = args.withIndex().mapNotNull { (i, a) ->
            when {
                a == "-t" || a == "--target-directory" -> args.getOrNull(i + 1)
                a.startsWith("--target-directory=") -> a.substringAfter('=')
                else -> null
            }
        }
        return when (name) {
            "cp", "mv", "install", "ln" -> listOfNotNull(plain.lastOrNull()) + targetDir
            "dd" -> args.filter { it.startsWith("of=") }.map { it.removePrefix("of=") }
            "sed" -> plain.drop(1)
            "chmod", "chown" -> plain.drop(1)
            else -> plain
        }
    }

    /**
     * The flags for a shell [command]. [inStartupFolder]: it starts in a start-up folder, so a
     * file it writes into its own folder lands there (as after `cd ~/.termux/boot`).
     */
    fun commandFlags(
        command: String,
        writtenPaths: Set<String> = emptySet(),
        depth: Int = 0,
        inStartupFolder: Boolean = false,
        atHome: Boolean = false,
        /** Wave 5, rule 2: judge unknowable write targets as start-up writes ([startupTarget]). */
        strict: Boolean = true,
    ): Set<Flag> {
        if (command.isBlank()) return emptySet()
        val flags = LinkedHashSet<Flag>()
        // What runs inside `$(…)`, `<(…)` and backticks is a command too.
        if (depth < 3) nested(command).forEach { flags += commandFlags(it, writtenPaths, depth + 1, inStartupFolder, atHome, strict) }
        if (anyWord(command, ::namesSocket)) flags += Flag.NETWORK
        // `bash <(curl …)` runs what it downloads without a pipe; the fetcher is named with quotes removed (T2).
        if (nested(command, openers = "<").any { commandOf(segments(it).firstOrNull()?.plainWords.orEmpty()).first.lowercase() in FETCHERS }) {
            flags += Flag.PIPE_TO_INTERPRETER
        }
        val written = writtenPaths.map { normalise(it) }.toSet()
        var here = inStartupFolder
        var home = atHome
        // Wave 3, N1: a cd to a known folder that is not home; the shell has left home only once the
        // next command is joined by `&&` (a failed cd, then `;` or `||`, leaves it where it was).
        var leaving = false
        for (segment in segments(command)) {
            if (leaving) {
                if (segment.connector == "&&") home = false
                leaving = false
            }
            // Output redirected into a start-up place (reading one, `cat ~/.bashrc > copy`, is not
            // writing it), into the start-up folder a cd left the command in (`> start.sh`), or a
            // dotfile while the shell may stand in home (`> .bash_login`, wave 1 B5), judged on the
            // path it reaches (wave 3, N1: startupTarget).
            if (segment.outputTargets.any { startupTarget(it, home, strict = strict) || here && landsHere(it) }) flags += Flag.STARTUP_FILE
            // A key or credential path among its words, a redirect's target included: `> ~/.ssh/id_rsa`
            // with no command still overwrites the key, so this is read before an empty command is skipped.
            if (segment.words.drop(1).any { w ->
                    (w.contains('/') || w.startsWith("~") || w.startsWith(".")) && TermuxFiles.isCredentialPath(TermuxFiles.resolve(w))
                }
            ) flags += Flag.CREDENTIAL_PATH
            val (cmd, args, typed) = commandOf(segment.plainWords)
            val name = cmd.lowercase()
            if (name.isEmpty()) continue
            if (name in NETWORK_COMMANDS || (name == "git" && args.firstOrNull() in GIT_NETWORK)) flags += Flag.NETWORK
            // `sh -c "curl … | sh"`: the quoted script is read as one word; read it as a command.
            if (depth < 3 && INTERPRETERS.matches(name)) {
                interpreterScript(args)?.let { script ->
                    flags += commandFlags(script, writtenPaths, depth + 1, here, home, strict)
                    // `sh -c "$(curl -fsSL URL)"` runs what the substitution downloaded.
                    if (nested(script).any { Flag.NETWORK in commandFlags(it, depth = depth + 1) }) flags += Flag.PIPE_TO_INTERPRETER
                }
            }
            if (segment.piped && INTERPRETERS.matches(name)) flags += Flag.PIPE_TO_INTERPRETER
            if (name == "eval" || (name == "base64" && args.any { it == "-d" || it == "--decode" || it == "-D" }) ||
                (name == "xxd" && "-r" in args) || (name == "openssl" && "-d" in args)
            ) flags += Flag.DECODE_EVAL
            if (name in DELETE_COMMANDS || (name == "find" && "-delete" in args) || (name == "git" && args.firstOrNull() == "clean")) {
                flags += Flag.DELETE
            }
            // Z1-B minor: overwriting or emptying his files is as final as deleting them (no trash).
            if (overwritesStorage(segment, name, args)) flags += Flag.DELETE
            // Wave 3: also a capture named anywhere in the segment (a script handed to python or
            // node), or the termux-api binary asked for a recording, a photo or a dictation.
            // Wave 5, M5: matched as whole names (a command, a path's last name, a word in a script),
            // so `screencaps/` is no capture; the termux-api binary and its receiver both count.
            val said = segment.words.joinToString(" ").lowercase().split(CAPTURE_TOKEN).filter { it.isNotEmpty() }.toSet()
            if (name in CAPTURE_COMMANDS || CAPTURE_COMMANDS.any { it in said } ||
                ("termux-api" in said || "com.termux.api" in said) && TERMUX_API_CAPTURES.any { it in said } ||
                name == "am" && args.firstOrNull() in setOf("start", "start-activity") && args.any { CAPTURE_INTENTS.containsMatchIn(it) }
            ) {
                flags += Flag.CAPTURE
            }
            // A text message or a call, named the same way: the command, a word in a script, or
            // the termux-api binary (or its receiver) asked for SmsSend or TelephonyCall.
            if (name in SMS_CALL_COMMANDS || SMS_CALL_COMMANDS.any { it in said } ||
                ("termux-api" in said || "com.termux.api" in said) && TERMUX_API_SMS_CALL.any { it in said }
            ) {
                flags += Flag.SMS_OR_CALL
            }
            // A write command naming a start-up place, or writing to one by any spelling (wave 3, N1).
            if ((name in WRITE_COMMANDS || name == "sed" && args.any { it.startsWith("-i") }) &&
                (segment.words.any { namesStartupPlace(it) } || writeTargets(name, args).any { startupTarget(it, home, strict = strict) })
            ) {
                flags += Flag.STARTUP_FILE
            }
            // A download, a new crontab or an unpacked archive that lands in a start-up place.
            if (writesStartupPlace(name, args, home, strict)) flags += Flag.STARTUP_FILE
            // `cd ~/.termux/boot && wget …`: a file written into the folder itself lands there.
            if (here && writesHere(name, args)) flags += Flag.STARTUP_FILE
            here = folderAfter(here, name, args)
            when (cdTo(name, args)) {
                CdTarget.HOME, CdTarget.UNKNOWN -> home = true
                CdTarget.AWAY -> leaving = true
                null -> Unit
            }
            if (written.isNotEmpty()) {
                val runs = listOf(cmd) + if (INTERPRETERS.matches(name)) args.take(1) else emptyList()
                if (runs.any { normalise(it) in written || normalise(typed) in written }) flags += Flag.RUNS_AGENT_FILE
            }
        }
        return flags
    }

    /**
     * Z1-B minor: whether a command overwrites, empties or removes his files in shared storage
     * ([namesStorage]): a `>` (not `>>`) into one, `truncate`, a `cp`/`install`/`ln` onto one, any
     * `mv` touching one (it leaves his folder), `tee` without `-a`, `dd of=`, `rsync --delete` or
     * `--remove-source-files`, `tar --remove-files`, and `find … -exec rm|truncate|shred`.
     */
    private fun overwritesStorage(segment: Segment, name: String, args: List<String>): Boolean {
        val replaces = segment.redirects.any { i ->
            val op = segment.words[i]
            '>' in op && !op.contains(">>") && !(op.endsWith('&') && segment.words.getOrNull(i + 1)?.all { it.isDigit() || it == '-' } == true) &&
                segment.words.getOrNull(i + 1)?.let(::namesStorage) == true
        }
        if (replaces) return true
        val plain = args.filter { !it.startsWith("-") }
        return when (name) {
            "truncate" -> plain.any(::namesStorage)
            "cp", "install", "ln" -> plain.lastOrNull()?.let(::namesStorage) == true
            "mv" -> plain.any(::namesStorage)
            "tee" -> "-a" !in args && "--append" !in args && plain.any(::namesStorage)
            "dd" -> args.any { it.startsWith("of=") && namesStorage(it.removePrefix("of=")) }
            "rsync" -> args.any { it.startsWith("--delete") || it == "--remove-source-files" }
            "tar" -> "--remove-files" in args
            "find" -> args.withIndex().any { (i, a) ->
                a in setOf("-exec", "-execdir", "-ok", "-okdir") && args.getOrNull(i + 1)?.substringAfterLast('/') in setOf("rm", "truncate", "shred", "unlink")
            }
            else -> false
        }
    }

    /** The script an interpreter is given to run: the word after `-c`, inside a short cluster too (`bash -lc "…"`). */
    private fun interpreterScript(args: List<String>): String? {
        val k = args.indexOfFirst { it.startsWith("-") && !it.startsWith("--") && 'c' in it.drop(1) }
        return if (k >= 0) args.getOrNull(k + 1) else null
    }

    /** Commands that run something on another machine or hand it data. */
    private val SEND_COMMANDS = setOf("ssh", "scp", "sftp", "rsync", "nc", "ncat", "netcat", "socat", "telnet", "ftp", "lftp", "mosh")
    private val WGET_SEND_OPTIONS = listOf("--post-data", "--post-file", "--body-data", "--body-file", "--method")
    private val WRITE_METHODS = setOf("POST", "PUT", "PATCH", "DELETE")

    /**
     * Whether a shell call sends data to another machine or runs something there (ssh, scp, rsync,
     * a raw socket, a curl or wget upload or POST, git push). A plain download is not a send. With
     * [seen] ([seenThisTurn]), a curl or wget of a link the turn did not show sends too when the
     * link has a query, or after a personal read. [YoloTripwire] asks about these after outside text came in.
     */
    internal fun sendsOut(toolName: String, inputJson: String, seen: OutwardActions.Seen? = null): Boolean {
        val obj = try {
            Json.parseToJsonElement(inputJson.ifBlank { "{}" }) as? JsonObject
        } catch (e: Exception) {
            android.util.Log.w("ShellRisk", "unreadable arguments for $toolName", e)
            null
        } ?: return false
        fun str(key: String) = (obj[key] as? JsonPrimitive)?.contentOrNull
        val command = when (toolName) {
            "termux_run_command" -> str("command") ?: listOfNotNull(str("executable"))
                .plus((obj["arguments"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull })
                .joinToString(" ")
            "termux_session_start", "shizuku_exec", "ssh_exec", "ssh_exec_saved" -> str("command").orEmpty()
            in WORKSPACE_SHELLS -> str("command").orEmpty()
            "termux_session_send" -> str("input").orEmpty()
            else -> return false
        }
        return commandSendsOut(command, seen = seen)
    }

    internal fun commandSendsOut(command: String, depth: Int = 0, seen: OutwardActions.Seen? = null): Boolean {
        if (command.isBlank()) return false
        if (anyWord(command, ::namesSocket)) return true
        if (depth < 3 && nested(command).any { commandSendsOut(it, depth + 1, seen) }) return true
        for (segment in segments(command)) {
            // Where the shell writes the output (`> a.pdf`, `2> err.log`) is neither a link nor sent anywhere.
            val (cmd, args) = commandOf(segment.plainWords)
            val name = cmd.lowercase()
            if (name in SEND_COMMANDS) return true
            if (name == "git" && args.firstOrNull() == "push") return true
            if (name == "curl" && curlSends(args)) return true
            if (name == "wget" && args.any { arg -> WGET_SEND_OPTIONS.any { arg.startsWith(it) } }) return true
            // A GET whose URL or header is built from `$(cat notes)`, a backtick or `$KEY` carries it out;
            // where the file lands (`-o $HOME/x`) is sent nowhere.
            if ((name == "curl" || name == "wget") && sentWords(name, args).any(::carriesSubstitution)) return true
            // The same rule as web_fetch (T1): a link whose exact URL this turn did not show.
            if ((name == "curl" || name == "wget") && seen != null &&
                linkArgs(name, args).any { OutwardActions.readsUnseen(it, seen) }
            ) return true
            // `sh -c "curl -d … "`: the quoted script is one word; read it as a command.
            if (depth < 3 && INTERPRETERS.matches(name) && interpreterScript(args)?.let { commandSendsOut(it, depth + 1, seen) } == true) {
                return true
            }
        }
        return false
    }

    private fun carriesSubstitution(word: String) = "$(" in word || '`' in word ||
        SHELL_VARIABLE.findAll(word).any { it.groupValues[1] !in BENIGN_VARIABLES }

    private val SHELL_VARIABLE = Regex("""\$\{?([A-Za-z_][A-Za-z0-9_]*)""")

    /** The shell's own folders: a link or header naming them carries nothing of his. */
    private val BENIGN_VARIABLES = setOf("HOME", "PREFIX", "TMPDIR", "PWD")

    /** Options whose value says where the download lands or the log goes (curl -o; wget -O, -P, -o). */
    private val CURL_OUTPUT_OPTIONS = setOf("-o", "--output", "--output-dir")
    private val WGET_OUTPUT_OPTIONS = setOf("-O", "--output-document", "-P", "--directory-prefix", "-o", "--output-file", "-a", "--append-output")

    /** curl and wget options whose value is the next word (none of them is a link, except --url, read as one). */
    private val CURL_VALUE_LETTERS = "AbcCdDeEFHKmoPQrtTuUwxXYyz".toSet()
    private val WGET_VALUE_LETTERS = "OoaPetTwUiBDIXlARQ".toSet()
    private val CURL_VALUE_OPTIONS = setOf(
        "--user-agent", "--cookie", "--cookie-jar", "--continue-at", "--data", "--data-ascii", "--data-binary",
        "--data-raw", "--data-urlencode", "--dump-header", "--referer", "--cert", "--cert-type", "--key", "--key-type",
        "--pass", "--form", "--form-string", "--header", "--proxy-header", "--config", "--max-time", "--output",
        "--output-dir", "--quote", "--range", "--upload-file", "--telnet-option", "--user", "--proxy-user",
        "--write-out", "--proxy", "--request", "--speed-limit", "--speed-time", "--time-cond", "--connect-timeout",
        "--retry", "--retry-delay", "--retry-max-time", "--limit-rate", "--resolve", "--connect-to", "--cacert",
        "--capath", "--interface", "--max-filesize", "--max-redirs", "--url-query", "--json", "--trace",
        "--trace-ascii", "--stderr", "--unix-socket", "--dns-servers", "--noproxy", "--oauth2-bearer", "--aws-sigv4",
        "--variable", "--local-port", "--ciphers",
    )
    private val WGET_VALUE_OPTIONS = setOf(
        "--output-document", "--output-file", "--append-output", "--directory-prefix", "--execute", "--tries",
        "--timeout", "--wait", "--user-agent", "--input-file", "--base", "--header", "--referer", "--post-data",
        "--post-file", "--body-data", "--body-file", "--method", "--user", "--password", "--http-user",
        "--http-password", "--load-cookies", "--save-cookies", "--domains", "--exclude-domains",
        "--include-directories", "--exclude-directories", "--level", "--accept", "--reject", "--quota",
        "--limit-rate", "--bind-address",
    )

    /**
     * A curl or wget's links: every http(s) word, and every word in a link's place (not an option
     * or its value, not a local path) that names a host, such as `x.example/c?d=1`: both tools
     * fetch that over http.
     */
    private fun linkArgs(name: String, args: List<String>): List<String> {
        val valueLetters = if (name == "curl") CURL_VALUE_LETTERS else WGET_VALUE_LETTERS
        val valueOptions = if (name == "curl") CURL_VALUE_OPTIONS else WGET_VALUE_OPTIONS
        val out = ArrayList<String>()
        var skipNext = false
        for (arg in args) {
            val word = arg.removePrefix("--url=")
            if (OutwardActions.isWebLink(word)) {
                out += word
                skipNext = false
                continue
            }
            if (skipNext) {
                skipNext = false
                continue
            }
            when {
                arg.startsWith("--") -> skipNext = '=' !in arg && arg in valueOptions
                // A cluster such as -sSLo: a value letter takes the rest of the word, or the next word when it is last.
                arg.startsWith("-") && arg.length > 1 -> skipNext = arg.drop(1).indexOfFirst { it in valueLetters } == arg.length - 2
                namesHost(arg) -> out += arg
            }
        }
        return out
    }

    /**
     * Whether [path] names a start-up place; a [folder] counts without its slash (`~/.termux`).
     * Wave 1, B5, by pattern, not by a list of names: any dot-path in Termux's home (`~/.x`,
     * `$HOME/.x`, either spelling of the home folder: the session shell sources ~/.bash_login, tmux
     * reads ~/.tmux.conf, git reads ~/.gitconfig), anything under $PREFIX/etc, the workspace's
     * `/root/.x`, /etc/profile(.d) and /etc/bash.bashrc (its `bash -l`), and [STARTUP_PATHS].
     */
    private fun namesStartupPlace(path: String, folder: Boolean): Boolean {
        val p = (if (folder) "$path/" else path).lowercase()
        if (STARTUP_PATHS.any { it in p } || p.startsWith(".termux/")) return true
        if ("/files/usr/etc" in p || "/etc/profile" in p || "/etc/bash.bashrc" in p) return true
        return HOME_PREFIXES.any { prefix ->
            var i = p.indexOf(prefix)
            var found = false
            while (i >= 0 && !found) {
                // A home spelling only where a word or a value starts (`--output=~/.x`, `'~/.x'`), not inside a link or a deeper path.
                val starts = prefix == "/files/home/" || i == 0 || p[i - 1] in "=:'\""
                found = starts && dotFirst(p.substring(i + prefix.length))
                i = p.indexOf(prefix, i + 1)
            }
            found
        }
    }

    /** How a path into Termux's home (or the workspace's /root) is written. */
    private val HOME_PREFIXES = listOf("~/", "\$home/", "\${home}/", "/files/home/", "/root/")

    /** Whether [rest] (a path under a home) starts with a dot-name: `.bash_login`, `.config/git/config`, not `.` or `..`. */
    private fun dotFirst(rest: String): Boolean {
        var r = rest.trimStart('/')
        while (r.startsWith("./")) r = r.removePrefix("./").trimStart('/')
        val first = r.substringBefore('/')
        return first.startsWith(".") && first != "." && first != ".."
    }

    /** Home, by the path it reaches (normalised): Termux's under either name, and the workspace's /root. */
    @android.annotation.SuppressLint("SdCardPath")
    private fun isHomeFolder(path: String): Boolean = TermuxFiles.normalise(path) in setOf(
        "/data/data/com.termux/files/home", "/data/user/0/com.termux/files/home", "/root",
    )

    private enum class CdTarget { HOME, AWAY, UNKNOWN }

    /**
     * Wave 3, N1: where a `cd` or `pushd` goes, judged on the path it reaches: home (a bare `cd`,
     * `~/.`, `$HOME`), a known folder that is not home, or unknown (`cd -`, a variable, a glob, any
     * `..`, so `cd ~/storage/..` is home as far as anyone can tell). Null for any other command;
     * `cd .` changes nothing.
     */
    private fun cdTo(name: String, args: List<String>): CdTarget? {
        if (name != "cd" && name != "pushd") return null
        val target = args.firstOrNull { it == "-" || !it.startsWith("-") } ?: return CdTarget.HOME
        if (target == "-") return CdTarget.UNKNOWN
        val expanded = expandKnown(target)
        if (UNKNOWABLE_TARGET.containsMatchIn(expanded) || unknowableTilde(expanded) || expanded.split('/').any { it == ".." }) return CdTarget.UNKNOWN
        if (expanded.startsWith("/")) return if (isHomeFolder(expanded)) CdTarget.HOME else CdTarget.AWAY
        return if (expanded.split('/').all { it.isEmpty() || it == "." }) null else CdTarget.AWAY
    }

    /**
     * Wave 1, B5; wave 3, N1: whether [tool] may start in Termux's home. Every Termux shell may: a
     * chat's commands and a session start there, and a cd in an earlier call may have failed, so it
     * proves nothing (only a `cd X &&` inside the command itself leaves home). Other shells: false.
     */
    @Suppress("UNUSED_PARAMETER")
    internal fun startsAtHome(tool: UIMessagePart.Tool, messages: List<UIMessage>): Boolean =
        tool.toolName in ShellApprovalText.TERMUX_SHELLS

    private fun namesStartupPlace(path: String): Boolean = namesStartupPlace(path, folder = false)

    /** `x.example`, `x.example:8080/c?d=1`, `10.0.0.2/a`: a host with a dot, not a path. */
    private fun namesHost(word: String): Boolean {
        val host = word.substringBefore('/').substringBefore('?').substringBefore('#')
        return '.' in host && host.first().isLetterOrDigit() && !host.endsWith(".") &&
            host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == ':' }
    }

    /** tar and unzip letters and long options that take a value (tar `-f a.tgz`, `-C dir`; unzip `-d dir`). */
    private val TAR_VALUE_LETTERS = "fCTXbHg".toSet()
    private val TAR_VALUE_OPTIONS = setOf("--file", "--directory", "--files-from", "--exclude-from", "--exclude", "--format")
    private val UNZIP_VALUE_LETTERS = "dP".toSet()

    /** Options whose value is a folder: a start-up folder named without its slash (`-P ~/.termux`) counts too. */
    private val DIRECTORY_OPTIONS = setOf("--output-dir", "-P", "--directory-prefix", "-C", "--directory", "-d")

    /**
     * Whether [name] writes into a start-up place ([STARTUP_PATHS]) through its arguments: a curl
     * or wget saving there (`-o`, `-O`, `-P` and their long forms, also inside a cluster such as
     * `-fsSLo` or `-qP`), any `crontab` but `crontab -l` (a file or `-` installs a new table, `-r`
     * removes it), or a tar or unzip unpacking there (`-C`, `--directory`, `-d`, in a cluster too).
     */
    private fun writesStartupPlace(name: String, args: List<String>, home: Boolean = false, strict: Boolean = true): Boolean {
        fun lands(words: List<Pair<String?, String>>, targets: Set<String>) =
            words.any { (option, value) ->
                option in targets && startupTarget(value, home, folder = option in DIRECTORY_OPTIONS, strict = strict)
            }
        return when (name) {
            "curl" -> lands(optionWords(args, CURL_VALUE_LETTERS, CURL_VALUE_OPTIONS), CURL_OUTPUT_OPTIONS)
            "wget" -> lands(optionWords(args, WGET_VALUE_LETTERS, WGET_VALUE_OPTIONS), WGET_OUTPUT_OPTIONS)
            "crontab" -> {
                // Only -l alone reads the table; a file or "-" installs one, -e edits it, -r removes it.
                "-l" !in args || args.filterIndexed { i, w -> args.getOrNull(i - 1) != "-u" && (w == "-" || !w.startsWith("-")) }
                    .isNotEmpty()
            }
            "tar" -> lands(optionWords(args, TAR_VALUE_LETTERS, TAR_VALUE_OPTIONS), setOf("-C", "--directory"))
            "unzip" -> lands(optionWords(args, UNZIP_VALUE_LETTERS, emptySet()), setOf("-d"))
            else -> false
        }
    }

    /** Folders named from the root, from home or from the shell's own folders: a path there lands in no cd'd folder. */
    private val ANCHORS = listOf("/", "~", "\$HOME", "\${HOME}", "\$PREFIX", "\${PREFIX}", "\$TMPDIR", "\${TMPDIR}")

    private fun anchored(path: String): Boolean = ANCHORS.any { path.startsWith(it) }

    /** Whether a written [path] lands in the folder the command runs in: a relative path, not `-` (the screen). */
    private fun landsHere(path: String): Boolean = path.isNotEmpty() && path != "-" && !anchored(path)

    /**
     * Whether the shell is in a start-up folder after running [name] [args], when it was in one
     * if [here]. A `cd` or `pushd` to a folder named from the root or home decides it; a relative
     * one (`cd boot`, `cd .`, `cd -`, `cd $D`) keeps it unless it names one itself; a bare `cd`
     * goes home. Every other command keeps it.
     */
    private fun folderAfter(
        here: Boolean,
        name: String,
        args: List<String>,
        namesFolder: (String) -> Boolean = { namesStartupPlace(it, folder = true) },
    ): Boolean {
        if (name != "cd" && name != "pushd") return here
        val target = args.firstOrNull { it == "-" || !it.startsWith("-") } ?: return false
        val names = namesFolder(target)
        return if (anchored(target)) names else here || names
    }

    /** The shell's folder after [command], when it started in a start-up folder if [here] ([folderAfter]). */
    private fun folderAfterCommand(
        command: String,
        here: Boolean,
        namesFolder: (String) -> Boolean = { namesStartupPlace(it, folder = true) },
    ): Boolean = segments(command).fold(here) { h, segment ->
        val (cmd, args) = commandOf(segment.plainWords)
        folderAfter(h, cmd.lowercase(), args, namesFolder)
    }

    /** The letters of a short-option cluster (`-fsSLO`) before the first one that takes a value. */
    private fun shortFlags(arg: String, valueLetters: Set<Char>): String =
        if (arg.startsWith("-") && !arg.startsWith("--")) arg.drop(1).takeWhile { it !in valueLetters } else ""

    /**
     * Whether [name] writes a file into the folder it runs in ([landsHere]): a write command
     * ([WRITE_COMMANDS], `sed -i`); a curl that saves (`-o`, `--output`, `--output-dir` here, or
     * `-O`/`--remote-name` without `--output-dir`); a wget, which saves into the folder unless its
     * `-O` or `-P` goes elsewhere or `-O -` prints it (its `-o`/`-a` log counts too); a tar that
     * unpacks, or an unzip, without a `-C`/`-d` elsewhere. Output redirects are read by the caller.
     */
    private fun writesHere(name: String, args: List<String>): Boolean {
        if (name in WRITE_COMMANDS || name == "sed" && args.any { it.startsWith("-i") }) return true
        fun values(words: List<Pair<String?, String>>, vararg options: String) = words.filter { it.first in options }.map { it.second }
        return when (name) {
            "curl" -> {
                val words = optionWords(args, CURL_VALUE_LETTERS, CURL_VALUE_OPTIONS)
                val dirs = values(words, "--output-dir")
                val remoteName = args.any { it == "--remote-name" || it == "--remote-name-all" || 'O' in shortFlags(it, CURL_VALUE_LETTERS) }
                (values(words, "-o", "--output") + dirs).any(::landsHere) || remoteName && dirs.isEmpty()
            }
            "wget" -> {
                val words = optionWords(args, WGET_VALUE_LETTERS, WGET_VALUE_OPTIONS)
                val saves = values(words, "-O", "--output-document").ifEmpty { values(words, "-P", "--directory-prefix").ifEmpty { listOf(".") } }
                (saves + values(words, "-o", "--output-file", "-a", "--append-output")).any(::landsHere)
            }
            "tar" -> tarExtracts(args) &&
                values(optionWords(args, TAR_VALUE_LETTERS, TAR_VALUE_OPTIONS), "-C", "--directory").ifEmpty { listOf(".") }.any(::landsHere)
            "unzip" -> values(optionWords(args, UNZIP_VALUE_LETTERS, emptySet()), "-d").ifEmpty { listOf(".") }.any(::landsHere)
            else -> false
        }
    }

    /** Whether a tar call unpacks: an `x` in its first word (`tar xzf`) or a short cluster (`-xzf`), or `--extract`/`--get`. */
    private fun tarExtracts(args: List<String>): Boolean = args.withIndex().any { (i, a) ->
        a == "--extract" || a == "--get" ||
            !a.startsWith("--") && (a.startsWith("-") || i == 0) && 'x' in a.removePrefix("-").takeWhile { it !in TAR_VALUE_LETTERS }
    }

    /**
     * Whether [tool] starts in a start-up folder because an earlier call in [messages] left the
     * shell there: a chat's Termux commands keep their folder from one call to the next (a
     * background run starts fresh, and a call's working_dir wins), and a session keeps it while it lives.
     */
    internal fun startsInStartupFolder(tool: UIMessagePart.Tool, messages: List<UIMessage>): Boolean =
        startsInFolder(tool, messages) { namesStartupPlace(it, folder = true) }

    /** [startsInStartupFolder] for any kind of folder [namesFolder] recognises. */
    private fun startsInFolder(tool: UIMessagePart.Tool, messages: List<UIMessage>, namesFolder: (String) -> Boolean): Boolean {
        val earlier = messages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>()
            .filter { it.isExecuted && it.toolCallId != tool.toolCallId }
        return when (tool.toolName) {
            "termux_run_command" -> earlier
                .filter { it.toolName == "termux_run_command" && argOf(it, "background") != "true" }
                .fold(false) { here, call ->
                    val start = argOf(call, "working_dir")?.takeIf { it.isNotBlank() }?.let(namesFolder)
                    folderAfterCommand(argOf(call, "command").orEmpty(), start ?: here, namesFolder)
                }
            "termux_session_send" -> {
                val session = argOf(tool, "session_id") ?: return false
                earlier.filter {
                    it.toolName == "termux_session_send" && argOf(it, "session_id") == session ||
                        it.toolName == "termux_session_start" && startedSessionId(it) == session
                }.fold(false) { here, call ->
                    folderAfterCommand(argOf(call, if (call.toolName == "termux_session_start") "command" else "input").orEmpty(), here, namesFolder)
                }
            }
            else -> false
        }
    }

    private val STARTED_SESSION = Regex(""""session_id"\s*:\s*"([^"]+)"""")

    /** The session id a termux_session_start call returned. */
    private fun startedSessionId(start: UIMessagePart.Tool): String? =
        start.output.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull { STARTED_SESSION.find(it.text)?.groupValues?.get(1) }

    /**
     * [args] read as options: each option that takes a value paired with that value, and each
     * other word paired with null. A value comes as `-o x`, `-ox`, `--output x` or `--output=x`; in
     * a short-option cluster (`-fsSLo x`, `-Lox`) the first letter that takes a value takes the
     * rest of the word, or the next word when it ends the cluster. Options that take no value are left out.
     */
    private fun optionWords(args: List<String>, valueLetters: Set<Char>, valueOptions: Set<String>): List<Pair<String?, String>> {
        val out = ArrayList<Pair<String?, String>>()
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            when {
                arg.startsWith("--") && arg.length > 2 -> {
                    val option = arg.substringBefore('=')
                    if ('=' in arg) {
                        out += option to arg.substringAfter('=')
                    } else if (option in valueOptions) {
                        args.getOrNull(i + 1)?.let { out += option to it }
                        i++
                    }
                }
                arg.startsWith("-") && arg.length > 1 -> {
                    val letters = arg.drop(1)
                    val k = letters.indexOfFirst { it in valueLetters }
                    if (k >= 0) {
                        val option = "-" + letters[k]
                        val rest = letters.substring(k + 1)
                        if (rest.isNotEmpty()) {
                            out += option to rest
                        } else {
                            args.getOrNull(i + 1)?.let { out += option to it }
                            i++
                        }
                    }
                }
                else -> out += null to arg
            }
            i++
        }
        return out
    }

    /**
     * A curl or wget's words that can carry data: its link words and the values of its options,
     * without the values of its output options (`-o x`, `-sSLo x`, `-qO x`): where the file lands
     * is sent nowhere.
     */
    private fun sentWords(name: String, args: List<String>): List<String> {
        val outputs = if (name == "curl") CURL_OUTPUT_OPTIONS else WGET_OUTPUT_OPTIONS
        val words = if (name == "curl") {
            optionWords(args, CURL_VALUE_LETTERS, CURL_VALUE_OPTIONS)
        } else {
            optionWords(args, WGET_VALUE_LETTERS, WGET_VALUE_OPTIONS)
        }
        return words.filter { (option, _) -> option !in outputs }.map { it.second }
    }

    /**
     * curl options that upload: data, forms, files, JSON, a query added by option, a header read
     * from a file, or a method that writes. Case matters (-D is a header dump). Short options are
     * read as [optionWords] reads them, inside a cluster too: the first letter that takes a value
     * takes the rest of the word or the next word (`-sXPOST`, `-sX POST`, `-sH @f`, `-sd @f`), and
     * `-Lo$OUT` saves to $OUT (its T is not -T).
     */
    private fun curlSends(args: List<String>): Boolean {
        if (args.any { arg ->
                arg.startsWith("--data") || arg.startsWith("--form") || arg == "--json" || arg.startsWith("--json=") ||
                    arg == "--upload-file" || arg.startsWith("--upload-file=") || arg == "--url-query" || arg.startsWith("--url-query=")
            }
        ) return true
        return optionWords(args, CURL_VALUE_LETTERS, CURL_VALUE_OPTIONS).any { (option, value) ->
            when (option) {
                "-d", "-F", "-T" -> true
                "-X", "--request" -> value.trim().uppercase() in WRITE_METHODS
                "-H", "--header" -> value.startsWith("@")
                else -> false
            }
        }
    }

    /** C1: the tools whose call a per-host task grant may cover ([HostGrantGrammar]). */
    internal val HOST_GRANT_TOOLS: Set<String> get() = HostGrantGrammar.TOOLS

    /**
     * C1: the one host [toolName]'s call reads when a per-host task grant may cover it, else null.
     * Fix round 1: only a call that matches [HostGrantGrammar] exactly (a bare curl/wget GET or HEAD
     * to stdout, an ssh login or loopback tunnel, optionally piped into one filter); anything else asks.
     */
    internal fun hostGrantTarget(toolName: String, inputJson: String): String? = HostGrantGrammar.host(toolName, inputJson)

    private fun normalise(path: String): String = TermuxFiles.normalise(TermuxFiles.resolve(path))

    /** The bodies of `$(…)`, `<(…)`, `>(…)` (not `$((…))` arithmetic) and backticks in [command]; [openers] picks which (backticks go with `$`). */
    private fun nested(command: String, openers: String = "$<>"): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < command.length - 1) {
            val c = command[i]
            if (c in openers && command[i + 1] == '(' && command.getOrNull(i + 2) != '(') {
                var depth = 0
                var j = i + 1
                while (j < command.length) {
                    if (command[j] == '(') depth++ else if (command[j] == ')' && --depth == 0) break
                    j++
                }
                out += command.substring(i + 2, j.coerceAtMost(command.length))
                i = j
            }
            i++
        }
        if ('$' in openers) Regex("`([^`]*)`").findAll(command).forEach { out += it.groupValues[1] }
        return out
    }

    /** The fetchers whose output `bash <(…)` runs. */
    private val FETCHERS = setOf("curl", "wget")

    /** T2: a word naming bash's socket paths, which open a connection when a redirect targets them. */
    private fun namesSocket(word: String): Boolean = word.lowercase().let { "/dev/tcp/" in it || "/dev/udp/" in it }

    /** T2: [test] holds for [command] as typed or for a word or redirect target with quotes removed ([segments]), as bash reads it. */
    private fun anyWord(command: String, test: (String) -> Boolean): Boolean =
        test(command) || segments(command).any { segment -> segment.words.any(test) }

    /** Files the agent wrote or edited in Termux in [messages], so running one of them is flagged. */
    fun writtenPaths(messages: List<UIMessage>): Set<String> = messages.asSequence()
        .flatMap { it.parts.asSequence() }
        .filterIsInstance<UIMessagePart.Tool>()
        .filter { it.isExecuted && (it.toolName == "termux_write_file" || it.toolName == "termux_edit_file") }
        .mapNotNull { tool ->
            try {
                ((Json.parseToJsonElement(tool.input) as? JsonObject)?.get("path") as? JsonPrimitive)?.contentOrNull
            } catch (e: Exception) {
                android.util.Log.w("ShellRisk", "unreadable write arguments", e)
                null
            }
        }
        .toSet()

    /** Every tool whose call gets a review: the shell tools and the workspace's command tools. */
    private val REVIEWED: Set<String> get() = ShellApprovalText.TOOLS + WORKSPACE_SHELLS

    /** A pending call's review: its flags, and where uncleared outside text entered the chat, if it did. */
    data class Review(val flags: Set<Flag>, val untrustedSource: String?) {
        /** A shell call reviewed this way does not ride an "Allow for this task" grant. */
        val suspendsGrant: Boolean get() = flags.isNotEmpty() || untrustedSource != null

        fun toJson(): JsonObject = buildJsonObject {
            put("flags", buildJsonArray { flags.forEach { add(it.wire) } })
            untrustedSource?.let { put("untrusted_source", it) }
        }

        companion object {
            const val METADATA_KEY = "approval_review"

            fun of(tool: UIMessagePart.Tool): Review? {
                val json = tool.metadata?.get(METADATA_KEY) as? JsonObject ?: return null
                val flags = (json["flags"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let(Flag::ofWire) }.toSet()
                return Review(flags, (json["untrusted_source"] as? JsonPrimitive)?.contentOrNull)
            }
        }
    }

    /**
     * Tools whose results carry text someone else wrote. Reading the agent's own notes or
     * history does not count; a page, a notification, a message or a file does. A listing, search
     * or description of his shared storage counts all the same ([listsHisStorage]).
     */
    private val SELF_AUTHORED = setOf(
        // Not workflow_dry_run: a dry run runs a workflow's read steps for real (a web fetch
        // among them), so its result can carry outside text.
        "memory_search", "conversation_search", "recent_chats", "get_job_history", "list_files",
        "find_files", "file_info", "calendar_query",
    )

    /**
     * list_files or file_info of a path, or find_files under a root, in his shared storage and
     * not in Axon's own output folders ([appPathIsPersonal]): the file names there are whatever
     * the people who sent him files, or the sites he downloaded from, chose.
     */
    private fun listsHisStorage(tool: UIMessagePart.Tool): Boolean = when (tool.toolName) {
        "list_files", "file_info" -> argOf(tool, "path")?.let(::appPathIsPersonal) == true
        "find_files" -> argOf(tool, "root")?.let(::appPathIsPersonal) == true
        else -> false
    }

    /** The screen tools: what they return is what his phone's own screen shows. */
    private val SCREEN_READS = setOf("read_window_tree", "find_node", "take_screenshot")

    private fun userText(message: UIMessage): String =
        message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

    /**
     * Words a bare go-ahead is made of, in English, Azerbaijani, Russian and Chinese: the words of
     * a spoken approval (VoiceDecision's VOICE_APPROVALS) and "keep going", "carry on", "go for it".
     */
    private val GO_AHEAD_WORDS = setOf(
        "ok", "okay", "k", "yes", "yeah", "yep", "sure", "go", "on", "ahead", "continue", "proceed", "do", "it", "please",
        "approve", "approved", "allow", "confirm", "keep", "going", "carry", "for",
        "hə", "he", "bəli", "olar", "davam", "et", "elə", "yaxşı", "oldu", "tamam", "razıyam", "təsdiq", "təsdiqlə",
        "icazə", "ver", "verirəm",
        "да", "давай", "ок", "окей", "ага", "угу", "продолжай", "дальше", "ладно", "хорошо", "вперёд", "вперед",
        "можно", "конечно", "разрешаю", "подтверждаю", "согласен", "согласна", "делай",
        "是", "好", "好的", "可以", "允许", "同意", "批准", "行",
    )
    private val NOT_A_WORD = Regex("""[^\p{L}\p{N}\s']""")
    private val SPACES = Regex("""\s+""")

    /** "ok, go on", "davam et", "давай": 1 to 4 words, all of them a go-ahead; a reply with no words (👍, "+") too. */
    internal fun isBareGoAhead(text: String): Boolean {
        if (text.isBlank()) return false
        val words = text.lowercase()
            .replace('’', '\'')
            // "İ".lowercase() leaves a combining dot that would split "İcazə" in two.
            .replace(Char(0x0307).toString(), "")
            .replace(NOT_A_WORD, " ")
            .replace(SPACES, " ")
            .trim()
            .split(' ')
            .filter { it.isNotEmpty() }
        return words.isEmpty() || words.size <= 4 && words.all { it in GO_AHEAD_WORDS }
    }

    /**
     * Where this turn starts: the owner's last message, or, while that is only a bare go-ahead
     * ("ok, go on"), the message before it. Outside text read before his "ok" still steers what
     * the agent does after it.
     */
    internal fun turnStart(messages: List<UIMessage>): Int {
        var start = messages.indexOfLast { it.role == MessageRole.USER && !CrewNotes.isCrewNote(it) }
        while (start >= 0 && isBareGoAhead(userText(messages[start]))) {
            val before = messages.subList(0, start).indexOfLast { it.role == MessageRole.USER && !CrewNotes.isCrewNote(it) }
            if (before < 0) break
            start = before
        }
        return start
    }

    /**
     * What this turn ([turnStart]) showed that vouches for a link ([OutwardActions.Seen]): his
     * typed words, without the screen blocks and forwards in them, and what the web tools
     * (pages, search, the browser) returned; for a link with a query only his words and search
     * results. The model's own words and other tools' output (an echo, a file, an SMS) never
     * vouch: the model can make them print any link. Each part keeps its newest [maxChars].
     */
    internal fun seenThisTurn(messages: List<UIMessage>, maxChars: Int = 200_000): OutwardActions.Seen {
        val start = turnStart(messages)
        if (start < 0) return OutwardActions.Seen()
        val text = StringBuilder()
        val queryText = StringBuilder()
        var personalRead = false
        for (message in messages.drop(start)) {
            // A sub-agent's report arrives as a user message; its words are the child's, not his.
            if (message.role == MessageRole.USER && !CrewNotes.isCrewNote(message) && message.parts.none { it is UIMessagePart.SubAgentResult }) {
                val own = TermuxIntentCheck.stripOutsideBlocks(userText(message))
                text.append(own).append('\n')
                queryText.append(own).append('\n')
            }
            for (tool in message.parts.filterIsInstance<UIMessagePart.Tool>()) {
                if (!tool.isExecuted) continue
                // Wave 1, B1: a phone shell can read his SMS, contacts or files in ways no name
                // matching sees (termux-sms-list, a variable, python -c), so any one counts.
                if (readsPersonalData(tool) || tool.toolName in PHONE_SHELLS) personalRead = true
                if (ToolResultProvenance.sourceOf(tool.toolName) != "web") continue
                val out = tool.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
                if (tool.toolName == "search_web") {
                    // Only the result's own links vouch for a link with a query: not the provider's
                    // answer (written from the model's query) and not the pages' passages.
                    val result = searchResultOf(out)
                    text.append(result?.let { JsonObject(it - "answer").toString() } ?: out).append('\n')
                    searchLinks(result).forEach { queryText.append(it).append('\n') }
                } else {
                    text.append(out).append('\n')
                }
            }
        }
        return OutwardActions.Seen(
            text = text.takeLast(maxChars).toString(),
            queryText = queryText.takeLast(maxChars).toString(),
            personalRead = personalRead,
        )
    }

    /** A search_web result as JSON, past the provenance line before it; null when it is not one. */
    private fun searchResultOf(out: String): JsonObject? {
        val start = out.indexOf('{')
        if (start < 0) return null
        return try {
            Json.parseToJsonElement(out.substring(start)) as? JsonObject
        } catch (e: Exception) {
            android.util.Log.w("ShellRisk", "unreadable search result", e)
            null
        }
    }

    /** The links a search result returned itself: each item's url and the image urls. */
    private fun searchLinks(result: JsonObject?): List<String> {
        if (result == null) return emptyList()
        val items = (result["items"] as? JsonArray).orEmpty()
            .mapNotNull { ((it as? JsonObject)?.get("url") as? JsonPrimitive)?.contentOrNull }
        val images = (result["images"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        return items + images
    }

    /**
     * His SMS, email, notifications, contacts and call log, a decrypted secret, what is on his
     * screen or in a field, a screenshot, where he is, his calendar ([PERSONAL_READ_TOOLS], the one
     * list the not_present refusal reads too).
     */
    private val PERSONAL_READS: Set<String> = PERSONAL_READ_TOOLS
    // Path patterns matched against the text of shell commands, never a file the app opens.
    // /mnt/sdcard, /mnt/user/ and /data/media/ are other names for the same storage.
    @android.annotation.SuppressLint("SdCardPath")
    // Z1-B minor: every /mnt/ path (runtime/, pass_through/, androidwritable/, installer/ views of it).
    private val SHARED_STORAGE = listOf("/sdcard", "/storage/", "content://", "~/storage/", "/mnt/", "/data/media/")

    /**
     * Whether [tool] read his personal data: [PERSONAL_READS], the clipboard, or a file in his
     * shared storage (read, listed, found or described). After one, any link the turn did not show
     * counts as carrying data out; in a turn he is not present for it is refused (requiresPresence).
     */
    internal fun readsPersonalData(tool: UIMessagePart.Tool): Boolean {
        // Z1-B minor: a workspace command made with /download on counts by what was true when it ran,
        // stamped on the part at the call ([WORKSPACE_DOWNLOAD_KEY]), not by what is true now.
        val stamped = (tool.metadata?.get(WORKSPACE_DOWNLOAD_KEY) as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()
        return if (stamped != null && tool.toolName in WORKSPACE_SHELLS) {
            readsPersonalData(tool.toolName, tool.input) { stamped }
        } else {
            readsPersonalData(tool.toolName, tool.input)
        }
    }

    /** The part key that records whether the calling chat's workspace had /download on when the command ran. */
    const val WORKSPACE_DOWNLOAD_KEY = "workspace_download"

    /**
     * [readsPersonalData] for a call not yet made: its name and its arguments. [downloadMounted]:
     * whether the workspace a command runs in shows his Download folder (default: any workspace, fail closed).
     */
    internal fun readsPersonalData(
        toolName: String,
        inputJson: String,
        downloadMounted: () -> Boolean = workspaceDownloadMounted,
    ): Boolean = when (toolName) {
        in PERSONAL_READS -> true
        // Its results in older chats are a message field's text, often someone else's.
        ToolResultProvenance.RETIRED_FIELD_READER -> true
        // Wave 1, B1: Shizuku runs as the shell user and reads anything on the phone (content
        // query of his SMS, dumpsys notification, screencap): only he may run it.
        "shizuku_exec" -> true
        "clipboard_tool" -> argOf(toolName, inputJson, "action") == "read"
        "read_file", "list_files", "file_info" -> appFileOnSharedStorage(argOf(toolName, inputJson, "path"))
        "find_files" -> appFileOnSharedStorage(argOf(toolName, inputJson, "root"))
        "termux_read_file" -> termuxFileOnSharedStorage(argOf(toolName, inputJson, "path"))
        // C3: /download in a workspace is his Download folder (a read-only copy of it); /upload holds
        // his attachments (Z1-B minor); an edit of either reads it first (C review m6).
        "workspace_read_file", "workspace_read_folder", "workspace_edit_file" -> argOf(toolName, inputJson, "path").let {
            underWorkspaceDownload(it) || underWorkspaceDir(it, me.rerere.workspace.WorkspaceManager.UPLOAD_DIR)
        }
        // A command can reach /download any way it likes (a glob, a variable, a script), so with it on
        // every command counts (C review m7: in the calling chat's own workspace, [downloadMounted]);
        // one that names /upload reads his attachments.
        in WORKSPACE_SHELLS -> downloadMounted() || argOf(toolName, inputJson, "command").orEmpty().contains("/upload")
        // Wave 1, B2: any other tool reads his files when a path in its arguments is in his shared
        // storage (show_image, edit_image, copy_file, telegram_send_document, zip_files, ...).
        else -> pathArguments(inputJson).any { path ->
            if (toolName.startsWith("termux_")) termuxFileOnSharedStorage(path) else appPathIsPersonal(path)
        }
    }

    /**
     * Wave 1, B2: every string in a call's arguments, at any depth (arrays included), that looks like
     * a path: a `file://` or `content://` link, or one line without spaces with a `/` in it or a `~`
     * start. A `file://` link is given as its path; web links are not paths.
     */
    private fun pathArguments(inputJson: String): List<String> {
        val root = try {
            Json.parseToJsonElement(inputJson.ifBlank { "{}" })
        } catch (e: Exception) {
            android.util.Log.w("ShellRisk", "unreadable arguments; no path read from them", e)
            return emptyList()
        }
        val out = ArrayList<String>()
        fun visit(element: kotlinx.serialization.json.JsonElement) {
            when (element) {
                is JsonObject -> element.values.forEach(::visit)
                is JsonArray -> element.forEach(::visit)
                is JsonPrimitive -> if (element.isString) element.content.trim().let { text ->
                    when {
                        text.isEmpty() || text.length > 4096 || '\n' in text -> Unit
                        text.startsWith("http://", ignoreCase = true) || text.startsWith("https://", ignoreCase = true) -> Unit
                        text.startsWith("file://", ignoreCase = true) -> out += text.substring(7).let { if (it.startsWith("/")) it else "/$it" }
                        text.startsWith("content://", ignoreCase = true) -> out += text
                        text.startsWith("/") || text.startsWith("~") || ('/' in text && text.none(Char::isWhitespace)) -> out += text
                    }
                }
                else -> Unit
            }
        }
        visit(root)
        return out
    }

    /**
     * Wave 1, B2: an app tool's path that is his: in his shared storage ([appFileOnSharedStorage])
     * and not in Axon's own Documents/Axon or Pictures/Axon. The folder is checked on the path as
     * written (dot-dot resolved by name) and on the canonical path (links resolved), and both must
     * be there, so a link or a dot-dot out of it still counts.
     */
    private fun appPathIsPersonal(raw: String): Boolean {
        if (!appFileOnSharedStorage(raw)) return false
        if (raw.startsWith("content://", ignoreCase = true)) return true
        val opened = try {
            me.rerere.rikkahub.data.ai.tools.local.AgentWorkspace.expand(raw)
        } catch (notReady: IllegalStateException) {
            raw
        }
        val canonical = try {
            me.rerere.rikkahub.data.ai.tools.local.PathSafetyGuard.canonicalize(opened)
        } catch (unresolved: java.io.IOException) {
            null
        }
        return listOfNotNull(byName(opened), canonical).any { onSharedStorage(it) && !inAxonFolder(it) }
    }

    /** [path] with `.`, `..` and `//` resolved by name. */
    private fun byName(path: String): String {
        val parts = ArrayDeque<String>()
        path.split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> parts.removeLastOrNull()
                else -> parts.addLast(segment)
            }
        }
        return parts.joinToString("/", prefix = "/")
    }

    /** Axon's own output folders in his shared storage (make_document, images it saved). */
    private val AXON_FOLDERS = listOf("Documents/Axon", "Pictures/Axon")

    /** The names of his shared storage's root ([AXON_FOLDERS] are read under these). */
    @android.annotation.SuppressLint("SdCardPath")
    private val SHARED_ROOT_NAMES = listOf("/storage/emulated/0/", "/storage/self/primary/", "/sdcard/", "/mnt/sdcard/", "/data/media/0/")

    /** Whether a resolved [path] is in one of [AXON_FOLDERS], under one of [SHARED_ROOT_NAMES]. */
    private fun inAxonFolder(path: String): Boolean {
        val rest = SHARED_ROOT_NAMES.firstOrNull { path.startsWith(it) }?.let { path.removePrefix(it) } ?: return false
        return AXON_FOLDERS.any { rest == it || rest.startsWith("$it/") }
    }

    /** A workspace path at or under [dir], resolved like [underWorkspaceDownload]. */
    private fun underWorkspaceDir(raw: String?, dir: String): Boolean {
        val path = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val parts = ArrayDeque<String>()
        path.replace('\\', '/').split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> parts.removeLastOrNull()
                else -> parts.addLast(segment)
            }
        }
        return parts.firstOrNull() == dir.trimStart('/')
    }

    /** A workspace path at or under /download, `.`, `..` and `//` resolved by name (the guest's own links never reach the copy). */
    private fun underWorkspaceDownload(raw: String?): Boolean {
        val path = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val parts = ArrayDeque<String>()
        path.replace('\\', '/').split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> parts.removeLastOrNull()
                else -> parts.addLast(segment)
            }
        }
        return parts.firstOrNull() == me.rerere.workspace.WorkspaceManager.DOWNLOAD_DIR.trimStart('/')
    }

    /**
     * Whether any workspace shows his Download folder at /download (WorkspaceManager.anyDownloadMount).
     * A test replaces it; when it can't be read it counts as on (fail closed).
     */
    @Volatile
    internal var workspaceDownloadMounted: () -> Boolean = {
        try {
            org.koin.core.context.GlobalContext.getOrNull()
                ?.getOrNull<me.rerere.workspace.WorkspaceManager>()?.anyDownloadMount() == true
        } catch (e: Exception) {
            android.util.Log.w("ShellRisk", "workspace Download mount unreadable; counted as on", e)
            true
        }
    }

    /**
     * An app file tool's path in his shared storage, decided on the path the tool opens: `~` is the
     * agent workspace (AgentWorkspace.expand), then symlinks, `/proc/self/root` and `..` are resolved
     * (PathSafetyGuard.canonicalize). The expanded path as written counts too, and alone when it
     * can't be resolved (the tool refuses such a path anyway).
     */
    private fun appFileOnSharedStorage(raw: String?): Boolean {
        val path = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val opened = try {
            me.rerere.rikkahub.data.ai.tools.local.AgentWorkspace.expand(path)
        } catch (notReady: IllegalStateException) {
            // No workspace yet (a JVM test): `~` is read as written.
            path
        }
        val canonical = try {
            me.rerere.rikkahub.data.ai.tools.local.PathSafetyGuard.canonicalize(opened)
        } catch (unresolved: java.io.IOException) {
            null
        }
        return onSharedStorage(opened) || canonical?.let(::onSharedStorage) == true
    }

    /**
     * A termux_read_file path in his shared storage, decided on the path Termux opens: `~/` and a
     * relative path are Termux's home, `.` and `..` resolved (TermuxFiles.resolve, normalise), and
     * home's `storage` folder links into his shared storage. Links inside home that lead out are
     * the tool's own check (rk_real).
     */
    private fun termuxFileOnSharedStorage(raw: String?): Boolean {
        val path = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val walk = termuxWalk(me.rerere.rikkahub.data.ai.tools.local.TermuxFiles.resolve(path))
        val opened = walk.opened
        return onSharedStorage(path) || walk.throughSharedStorage || onSharedStorage(opened) ||
            TERMUX_STORAGE.any { opened == it || opened.startsWith("$it/") }
    }

    /**
     * Wave 1, B4: whether a path Termux resolved (realpath's answer, rk_real) is in his shared
     * storage, or unknown (blank). Read like a walk, so /storage, /sdcard, /mnt and home's storage
     * links all count.
     */
    internal fun resolvesIntoSharedStorage(real: String?): Boolean {
        val path = real?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        if (!path.startsWith("/")) return true
        val walk = termuxWalk(path)
        return walk.throughSharedStorage || onSharedStorage(path) || onSharedStorage(walk.opened)
    }

    /** Where a Termux path walk ends, and whether it ever stood inside his shared storage on the way. */
    internal class TermuxWalk(val opened: String, val throughSharedStorage: Boolean)

    /**
     * The path Termux opens for [path], walked one segment at a time the way the kernel does:
     * empty and `.` segments are skipped, `..` steps back from what was reached so far, and
     * reaching `/proc/<self|thread-self|pid>[/task/<tid>]/root` jumps to `/`, `…/cwd` to the
     * command's working directory (Termux's home), wherever in the path that happens (after a
     * root jump, a `//`, a `/./` or a `..`). Each segment is read once, so it always ends.
     * A `..` is resolved by name only strictly inside Termux's files dir: elsewhere Android's links
     * (/data/user/0 and /data/data, /proc/thread-self, /proc/net) send the kernel's `..` somewhere
     * the walk can't see, so a `..` that steps back from anything else counts as his storage.
     */
    internal fun termuxWalk(path: String): TermuxWalk {
        val reached = ArrayList<String>()
        var throughShared = false
        for (segment in path.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    if (reached.isNotEmpty() && !strictlyInsideTermuxFiles(reached)) throughShared = true
                    reached.removeLastOrNull()
                }
                else -> {
                    reached.add(segment)
                    when (procLinkAt(reached)) {
                        "root" -> reached.clear()
                        "cwd" -> {
                            reached.clear()
                            reached.addAll(TERMUX_HOME_SEGMENTS)
                        }
                        // Another process's cwd, or an open file or mapping: where it points is unknown here.
                        "unknown" -> throughShared = true
                    }
                    // Z1-B minor: /dev/fd/N, /dev/stdin and the like are links to whatever is open.
                    if (reached.firstOrNull() == "dev" && (reached.getOrNull(1) == "fd" && reached.size >= 3 ||
                            reached.size == 2 && reached[1] in setOf("stdin", "stdout", "stderr", "fd"))
                    ) {
                        throughShared = true
                    }
                    // Fail closed: the kernel follows ~/storage/shared or /sdcard (links into his
                    // storage) before a later `..`, which this walk resolves by name only. Once the
                    // walk has stood inside his storage, the path counts as his storage.
                    if (insideSharedStorage(reached)) throughShared = true
                }
            }
        }
        return TermuxWalk("/" + reached.joinToString("/"), throughShared)
    }

    /** Whether [reached] is inside his shared storage: a child of home's `storage` folder, or under a shared-storage root. */
    @android.annotation.SuppressLint("SdCardPath")
    private fun insideSharedStorage(reached: List<String>): Boolean {
        val here = "/" + reached.joinToString("/")
        return TERMUX_STORAGE.any { here.startsWith("$it/") } ||
            here == "/sdcard" || SHARED_STORAGE_ROOTS.any { here.startsWith(it) }
    }

    /** Shared-storage roots (SHARED_STORAGE without the content:// and ~/ forms, which a resolved path never has). */
    @android.annotation.SuppressLint("SdCardPath")
    private val SHARED_STORAGE_ROOTS = listOf("/sdcard/", "/storage/", "/mnt/", "/data/media/")

    /**
     * What [reached] is when it is exactly /proc/<self|thread-self|pid>[/task/<tid>]/<link>: "root" (any
     * process: /), "cwd" (only the read script's own, self or thread-self: Termux's home), or
     * "unknown" for another process's cwd and any fd or map_files entry, which can point anywhere
     * (a shell that cd'd into his storage, a file it holds open).
     */
    private fun procLinkAt(reached: List<String>): String? {
        if (reached.firstOrNull() != "proc") return null
        val owner = reached.getOrNull(1) ?: return null
        val own = owner == "self" || owner == "thread-self"
        if (!own && (owner.isEmpty() || !owner.all(Char::isDigit))) return null
        val rest = if (reached.size >= 4 && reached[2] == "task" && reached[3].isNotEmpty() && reached[3].all(Char::isDigit)) {
            reached.subList(4, reached.size)
        } else {
            reached.subList(2, reached.size)
        }
        return when (rest.singleOrNull()) {
            "root" -> "root"
            "cwd" -> if (own) "cwd" else "unknown"
            "fd", "map_files" -> "unknown"
            else -> null
        }
    }

    private val TERMUX_HOME_SEGMENTS = me.rerere.rikkahub.data.ai.tools.local.TERMUX_HOME.split('/').filter { it.isNotEmpty() }

    /** Termux's files dir under both of its names, as walk segments. */
    private val TERMUX_FILES_SEGMENTS = listOf(
        listOf("data", "data", "com.termux", "files"),
        listOf("data", "user", "0", "com.termux", "files"),
    )

    /** Whether [reached] is below Termux's files dir (not the dir itself). */
    private fun strictlyInsideTermuxFiles(reached: List<String>): Boolean =
        TERMUX_FILES_SEGMENTS.any { files -> reached.size > files.size && reached.subList(0, files.size) == files }

    /** Termux home's `storage` folder, under both names of its home. */
    @android.annotation.SuppressLint("SdCardPath")
    private val TERMUX_STORAGE = listOf(
        "${me.rerere.rikkahub.data.ai.tools.local.TERMUX_HOME}/storage",
        "/data/user/0/com.termux/files/home/storage",
    )

    /**
     * A path in his shared storage, as written. A relative path counts from the root (the app's
     * working directory), and `..` is resolved first, so `sdcard/x` or `/data/../sdcard/x` can't pass.
     */
    private fun onSharedStorage(raw: String?): Boolean {
        val path = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (path.startsWith("content://", ignoreCase = true) || path.startsWith("~/")) return SHARED_STORAGE.any { path.startsWith(it) }
        // '/'-separated on every platform (java.nio would use '\' on a desktop JVM).
        val parts = ArrayDeque<String>()
        path.split('/').forEach { segment ->
            when (segment) {
                "", "." -> Unit
                ".." -> parts.removeLastOrNull()
                else -> parts.addLast(segment)
            }
        }
        val normalized = parts.joinToString("/", prefix = "/")
        return SHARED_STORAGE.any { normalized.startsWith(it) || "$normalized/".startsWith(it) }
    }

    /** Tools that read his personal data beyond [readsPersonalData]'s list, for a host grant's pause (fix round 2). */
    private val HOST_GRANT_PAUSING_READS = setOf(
        "transcribe_audio_file", "take_photo", "record_audio", "list_zip_contents", "conversation_search", "recent_chats",
    )

    /** The shells on his phone and in the workspace: any call of one that is not a grant's own read pauses that grant. */
    private fun pausesHostGrant(tool: UIMessagePart.Tool): Boolean =
        tool.toolName.startsWith("termux_") || tool.toolName in WORKSPACE_SHELLS ||
            tool.toolName in setOf("shizuku_exec", "ssh_exec", "ssh_exec_saved", "exec_job_read", "exec_job_stop") ||
            readsPersonalData(tool) || tool.toolName in HOST_GRANT_PAUSING_READS

    /**
     * Fix round 2: whether anything since his host grant for [host] was made (at the call [origin])
     * would pause it, over its whole life, his later messages included: outside text other than that
     * host's own grammar reads; any other Termux, Shizuku, ssh or workspace shell call (folded, not
     * parsed); any personal read ([readsPersonalData] and [HOST_GRANT_PAUSING_READS]). A grant whose
     * call is out of view can't be checked, so it counts as paused. The loop then pauses it for good.
     */
    internal fun hostGrantPausedSince(messages: List<UIMessage>, origin: String, host: String): Boolean {
        val start = messages.indexOfFirst { message -> message.parts.any { it is UIMessagePart.Tool && it.toolCallId == origin } }
        if (start < 0) return true
        fun ownRead(tool: UIMessagePart.Tool) = tool.toolName == "termux_run_command" && hostGrantTarget(tool.toolName, tool.input) == host
        if (untrustedSourceFrom(messages, start, ::ownRead) != null) return true
        return messages.drop(start).any { message ->
            message.parts.filterIsInstance<UIMessagePart.Tool>().any { it.isExecuted && !ownRead(it) && pausesHostGrant(it) }
        }
    }

    /**
     * Fix round 1 (m1): whether this turn read his personal data, for a host grant's pause: a
     * personal read ([readsPersonalData]), or a shell command he approved whose words reach his
     * storage ([namesStorage]: `cat ~/storage/shared/…`, `grep -R … ~`, a glob over a path).
     */
    internal fun personalReadThisTurn(messages: List<UIMessage>): Boolean {
        val start = turnStart(messages)
        if (start < 0) return false
        return messages.drop(start).any { message ->
            message.parts.filterIsInstance<UIMessagePart.Tool>().any { it.isExecuted && (readsPersonalData(it) || shellReadsStorage(it)) }
        }
    }

    /** The shell tools that run on his phone, by the argument that holds their command. */
    private val PHONE_SHELLS: Map<String, String> =
        ShellApprovalText.PHONE_SHELL_TOOLS.associateWith { if (it == "termux_session_send") "input" else "command" }

    private fun shellReadsStorage(tool: UIMessagePart.Tool): Boolean {
        val key = PHONE_SHELLS[tool.toolName] ?: return false
        val command = argOf(tool, key) ?: listOfNotNull(argOf(tool, "executable")).plus(
            try {
                ((Json.parseToJsonElement(tool.input.ifBlank { "{}" }) as? JsonObject)?.get("arguments") as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            } catch (e: Exception) {
                android.util.Log.w("ShellRisk", "unreadable arguments for ${tool.toolName}", e)
                emptyList()
            },
        ).joinToString(" ")
        return segments(command).any { segment -> segment.words.any(::namesStorage) }
    }

    /**
     * A shell word that reaches his storage: it names it (`storage`, `sdcard`, `content://`, `/mnt/`,
     * `/data/media`), the Termux walk finds a path in it there, it is home itself (`~`, `$HOME`; a
     * recursive read follows `~/storage`), or it is a path with a glob in it. A web link's own path is not one.
     */
    private fun namesStorage(word: String): Boolean {
        val w = word.lowercase()
        if (w.startsWith("http://") || w.startsWith("https://")) return false
        if (listOf("storage", "sdcard", "content://", "/mnt/", "/data/media").any { it in w }) return true
        if (w == "~" || w == "~/" || w == "\$home" || w == "\${home}") return true
        val start = w.indexOfFirst { it == '/' || it == '~' }
        if (start < 0) return false
        val path = w.substring(start)
        return path.any { it == '*' || it == '?' || it == '[' } || termuxFileOnSharedStorage(path)
    }

    /**
     * The first source this turn ([turnStart]) that brought in outside text he has not cleared
     * ([UIMessageAnnotation.OutsideTextCleared]): "screen" or "forwarded" when a message of his
     * carried what was on screen or a forward, a sub-agent's report, a document, photo or video he
     * attached ("document", "image", "video"), a compaction summary of uncleared outside text
     * ("summary"), the provider's own web search, or a tool. Shell output counts as
     * [shellOutputIsOutside] says (ssh always; a phone or workspace command when it reached the
     * network or his data). Calls [ignore] names are skipped (a host grant's own reads).
     */
    fun untrustedSourceThisTurn(messages: List<UIMessage>, ignore: (UIMessagePart.Tool) -> Boolean = { false }): String? {
        val start = turnStart(messages)
        if (start < 0) return null
        return untrustedSourceFrom(messages, start, ignore, clearedIn(messages))
    }

    /**
     * The first outside text anywhere in this chat that he has not cleared with "I trust this chat"
     * ([UIMessageAnnotation.OutsideTextCleared]), or null. The same sources as
     * [untrustedSourceThisTurn], read from the first message on, a compaction summary included.
     * While this is not null, risky actions ask whichever message brought the text in: the grant
     * pause, YOLO's tripwire, a shell call's review, his own "remember" and "@Name".
     *
     * [skipOwnScreen] true leaves out his phone's own screen as a source: the screen tools' results
     * ([SCREEN_READS]: read_window_tree, find_node, take_screenshot) and a
     * message of his carrying "[Screen context" from the quick tile or the assist overlay, with the
     * screenshot sent in that same message. A caller deciding whether a tap on the screen (OK,
     * Confirm) should ask passes true: what the screen showed is what the tap acts on, so only
     * outside text from anywhere else should make it ask. Every other caller keeps the default.
     */
    fun untrustedSourceInChat(
        messages: List<UIMessage>,
        skipOwnScreen: Boolean = false,
        ignore: (UIMessagePart.Tool) -> Boolean = { false },
    ): String? = untrustedSourceFrom(messages, 0, ignore, clearedIn(messages), skipOwnScreen)

    /**
     * What vouches for a link while outside text in the chat is not cleared: what this turn showed
     * ([seenThisTurn]) when this turn itself read outside text or any of his personal data, so a
     * secret or his location read now still cannot leave by an unseen link; otherwise every link
     * ([OutwardActions.Seen.allLinks]), since the text came in an earlier message. Writes, headers
     * and every other rule still ask.
     */
    internal fun linksSeenInChat(messages: List<UIMessage>): OutwardActions.Seen {
        val turn = seenThisTurn(messages)
        return if (turn.personalRead || untrustedSourceThisTurn(messages) != null) turn else OutwardActions.Seen(allLinks = true)
    }

    /** His newest "I trust this chat": the index of the message holding it, and when he tapped. */
    private data class Cleared(val index: Int, val atMs: Long)

    /** The mark with the latest tap in [messages] (the later message on a tie), or null when he never tapped. */
    private fun clearedIn(messages: List<UIMessage>): Cleared? {
        var found: Cleared? = null
        for (index in messages.indices) {
            for (mark in messages[index].annotations) {
                if (mark !is UIMessageAnnotation.OutsideTextCleared) continue
                val current = found
                if (current == null || mark.atMs >= current.atMs) found = Cleared(index, mark.atMs)
            }
        }
        return found
    }

    /**
     * [untrustedSourceThisTurn] from message [start] on, his later messages included. With a mark
     * ([cleared]) a tool call counts only when it started after the tap; a part with no start time,
     * and what a message of his carries, count only when their message sits after the marked one,
     * or is the marked reply and was written to again after the tap (a Continue).
     */
    private fun untrustedSourceFrom(
        messages: List<UIMessage>,
        start: Int,
        ignore: (UIMessagePart.Tool) -> Boolean,
        cleared: Cleared? = null,
        skipOwnScreen: Boolean = false,
    ): String? {
        for (index in start.coerceAtLeast(0) until messages.size) {
            val message = messages[index]
            val afterMark = cleared == null || index > cleared.index ||
                index == cleared.index && writtenAfter(message, cleared.atMs)
            if (afterMark && message.role == MessageRole.USER) ownMessageSource(message, skipOwnScreen)?.let { return it }
            if (afterMark && message.role == MessageRole.ASSISTANT) providerSearchIn(message)?.let { return it }
            for (tool in message.parts.filterIsInstance<UIMessagePart.Tool>()) {
                if (!tool.isExecuted || ignore(tool)) continue
                // A refused call that never ran holds only the app's own refusal. One he re-ran
                // later (Re-run keeps the refused state) holds what the tool really read.
                if (tool.approvalState is ToolApprovalState.Denied && tool.executionStartedAt == null) continue
                if (cleared != null) {
                    val started = tool.executionStartedAt
                    if (!(if (started != null) started > cleared.atMs else afterMark)) continue
                }
                if (skipOwnScreen && tool.toolName in SCREEN_READS) continue
                if (ToolResultProvenance.isImportedSkillResult(tool)) return tool.toolName
                val source = ToolResultProvenance.sourceOf(tool.toolName) ?: continue
                when {
                    source == "shell" -> if (shellOutputIsOutside(tool, messages)) return tool.toolName
                    source == "local" && tool.toolName in SELF_AUTHORED && !listsHisStorage(tool) -> Unit
                    else -> return tool.toolName
                }
            }
        }
        return null
    }

    /**
     * What a message of his brought in from outside, or null: a compaction summary that carries no
     * mark (it stands for messages the model no longer sees; ContextCompactionView marks a summary
     * whose messages were clean), the screen, a forward, a sub-agent's report, an attachment.
     */
    private fun ownMessageSource(message: UIMessage, skipOwnScreen: Boolean): String? {
        val text = userText(message)
        if (text.startsWith(me.rerere.rikkahub.data.ai.ContextCompactionView.SUMMARY_HEADER)) return "summary"
        val screen = "[Screen context" in text
        if (screen && !skipOwnScreen) return "screen"
        if (text.lineSequence().any { it.trimStart().startsWith("[Forwarded from ") }) return "forwarded"
        // A sub-agent's report starts the parent's turn as a user message: its text came from
        // whatever the child read.
        if (message.parts.any { it is UIMessagePart.SubAgentResult }) return "subagent_dispatch"
        // A document, photo or video he attached (the composer, the share sheet or Telegram) holds
        // other people's words, read into the turn as read_file would read them. The screenshot
        // sent with a screen block is that same screen.
        if (message.parts.any { it is UIMessagePart.Document }) return "document"
        if (!screen && message.parts.any { it is UIMessagePart.Image }) return "image"
        if (message.parts.any { it is UIMessagePart.Video }) return "video"
        return null
    }

    /**
     * The provider's own web search on a reply: a tool the provider ran itself (search, page
     * reading) or a page it cited. Neither goes through the app's tools, so neither has a start time.
     */
    private fun providerSearchIn(message: UIMessage): String? {
        val serverTool = message.parts.firstOrNull {
            it is UIMessagePart.ServerTool && it.status != ServerToolStatus.FAILED
        } as? UIMessagePart.ServerTool
        if (serverTool != null) return serverTool.toolName.ifBlank { "provider_search" }
        return if (message.annotations.any { it is UIMessageAnnotation.UrlCitation }) "provider_search" else null
    }

    /** Whether [message] was finished again after [atMs]: a reply continued after his tap. */
    private fun writtenAfter(message: UIMessage, atMs: Long): Boolean {
        val finished = message.finishedAt ?: return false
        return finished.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds() > atMs
    }

    private fun argOf(tool: UIMessagePart.Tool, key: String): String? = argOf(tool.toolName, tool.input, key)

    private fun argOf(toolName: String, inputJson: String, key: String): String? = try {
        ((Json.parseToJsonElement(inputJson.ifBlank { "{}" }) as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull
    } catch (e: Exception) {
        android.util.Log.w("ShellRisk", "unreadable arguments for $toolName", e)
        null
    }

    /**
     * Whether a shell call's output may carry someone else's text (wave 1, B3): ssh's always does
     * (a server's log or a file there can say anything); a phone or workspace command's does when
     * [outsideCommand] says so; reading a job or a session does when its command did (`git clone`
     * then `exec_job_read`, an `ssh` session's screen). A job no record explains counts as outside.
     * Residual: `cat` of a file an earlier command downloaded into his home.
     */
    private fun shellOutputIsOutside(tool: UIMessagePart.Tool, messages: List<UIMessage>): Boolean {
        val store = me.rerere.rikkahub.data.ai.exec.ExecJobs.store
        return when (tool.toolName) {
            "ssh_exec", "ssh_exec_saved" -> true
            "exec_job_read" -> {
                val job = argOf(tool, "job_id")?.let { store?.get(it) } ?: return true
                outsideCommand(job.command)
            }
            "termux_session_read", "termux_session_send" -> {
                val session = argOf(tool, "session_id") ?: return true
                val started = store?.list()?.firstOrNull {
                    it.surface == me.rerere.rikkahub.data.ai.exec.ExecSurface.TERMUX_SESSION && it.handle == session
                }?.command.orEmpty()
                outsideCommand(started) || messages.any { m ->
                    m.parts.filterIsInstance<UIMessagePart.Tool>().any {
                        it.toolName == "termux_session_send" && argOf(it, "session_id") == session &&
                            outsideCommand(shellCommandText(it.toolName, it.input).orEmpty())
                    }
                }
            }
            // A background job's captured output: outside when the job it reads reached the network
            // or his data, or when no start in this chat explains it. A listing of every job (no id)
            // is outside unless each job it lists is a local one started here.
            "workspace_background_status" -> {
                val starts = messages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Tool>()
                    .filter { it.isExecuted && it.toolName == "workspace_run_background" }
                fun outsideStart(start: UIMessagePart.Tool) = outsideCommand(shellCommandText(start.toolName, start.input).orEmpty())
                fun localStart(job: String) = starts.any { startedTaskId(it) == job && !outsideStart(it) }
                val id = argOf(tool, "id")
                val listed = if (id == null) listedTaskIds(tool) else null
                when {
                    id != null -> {
                        val relevant = starts.filter { startedTaskId(it) == id }
                        relevant.isEmpty() || relevant.any(::outsideStart)
                    }
                    listed != null -> listed.any { !localStart(it) }
                    // An answer that is not a listing: judge it by every job this chat started.
                    else -> starts.isEmpty() || starts.any(::outsideStart)
                }
            }
            else -> outsideCommand(shellCommandText(tool.toolName, tool.input).orEmpty())
        }
    }

    /** Commands whose output is someone else's text: content providers, system dumps and logs (and every `termux-*` read). */
    private val OUTSIDE_COMMANDS = setOf("content", "dumpsys", "logcat", "cmd")

    /** Commands that read a whole folder tree: given his home, they reach his storage through ~/storage. */
    private val TREE_READERS = setOf("grep", "egrep", "fgrep", "rg", "ag", "find", "fd", "tar", "zip", "rsync", "du")

    /**
     * Wave 1, B3: whether a phone or workspace command's output carries someone else's text: it
     * reached the network; any of its commands is a Termux:API one (`termux-*`), `content`,
     * `dumpsys`, `logcat` or `cmd`; or it names his storage ([namesStorage]; home itself only for a
     * command that reads a whole tree), or the workspace's /download or /upload.
     */
    internal fun outsideCommand(command: String, depth: Int = 0): Boolean {
        if (command.isBlank()) return false
        if (Flag.NETWORK in commandFlags(command)) return true
        if (anyWord(command) { it.lowercase().let { w -> "/download" in w || "/upload" in w } }) return true
        if (depth < 3 && nested(command).any { outsideCommand(it, depth + 1) }) return true
        return segments(command).any { segment ->
            val (cmd, args) = commandOf(segment.plainWords)
            val name = cmd.lowercase()
            name.startsWith("termux-") || name in OUTSIDE_COMMANDS ||
                (depth < 3 && INTERPRETERS.matches(name) && interpreterScript(args)?.let { outsideCommand(it, depth + 1) } == true) ||
                segment.words.any { word -> if (isHome(word)) name in TREE_READERS else namesStorage(word) }
        }
    }

    private fun isHome(word: String): Boolean = word.lowercase() in setOf("~", "~/", "\$home", "\${home}")

    /** The shell text of a shell call: its command, its typed input, or executable plus arguments. */
    internal fun shellCommandText(toolName: String, inputJson: String): String? = termuxCommandText(toolName, inputJson)

    private val STARTED_ID = Regex(""""id"\s*:\s*"([^"]+)"""")

    /** The task id a workspace_run_background call returned. */
    private fun startedTaskId(start: UIMessagePart.Tool): String? =
        start.output.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull { STARTED_ID.find(it.text)?.groupValues?.get(1) }

    /** The job ids a workspace_background_status listing names, or null when its answer is not a listing. */
    private fun listedTaskIds(status: UIMessagePart.Tool): List<String>? {
        val text = status.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        if ("\"processes\"" !in text) return null
        return STARTED_ID.findAll(text).map { it.groupValues[1] }.toList()
    }

    /**
     * The review a card shows: the one stamped when the call was held for approval, or (for a call
     * stamped before reviews existed) its flags read from the arguments.
     */
    fun cardReview(tool: UIMessagePart.Tool): Review? =
        Review.of(tool) ?: if (tool.toolName in REVIEWED) Review(assess(tool.toolName, tool.input), null) else null

    /** The review stamped on a pending shell call; null for tools this does not cover. */
    fun reviewFor(tool: UIMessagePart.Tool, messages: List<UIMessage>): Review? {
        if (tool.toolName in WORKSPACE_FILE_WRITERS) {
            // Wave 1, B5: a workspace file write is reviewed only for a start-up file, so its card holds.
            val flags = assess(tool.toolName, tool.input)
            return if (flags.isEmpty()) null else Review(flags, untrustedSourceInChat(messages))
        }
        if (tool.toolName !in REVIEWED) return null
        // Outside text anywhere in the chat that he has not cleared, not only this turn's.
        val untrusted = untrustedSourceInChat(messages)
        return Review(
            flags = assess(
                tool.toolName, tool.input, writtenPaths(messages), pending = true, startsInStartupFolder(tool, messages),
                atHome = startsAtHome(tool, messages),
                // Wave 5, rule 2: targets nobody can name count only after outside text.
                strictTargets = untrusted != null,
            ),
            untrustedSource = untrusted,
        )
    }
}
