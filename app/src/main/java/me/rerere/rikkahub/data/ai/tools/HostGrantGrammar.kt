package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The tool part's metadata key that marks a call a host grant covered: its host (GenerationLoop). */
internal const val HOST_GRANT_KEY = "host_grant"

/**
 * C1: what "Allow <host> for this task" can cover, as an allow-list grammar a call must match
 * exactly (fix round 1 ruling), cut down at the root in fix round 2. Anything it does not
 * recognise is not covered and asks as before.
 *
 * - Only termux_run_command, in shell-line mode, with only `command` (and `timeout_seconds`):
 *   never executable mode, `working_dir` or `background`. A session (termux_session_start) is
 *   typed into his interactive shell, so it is never covered; ssh is never covered.
 * - One command, optionally piped into ONE filter. Words are separated by spaces only. No `;`,
 *   `&&`, `||`, `&`, backticks, `$(`, `$VAR`, newlines, tabs, here-docs or here-strings, and no
 *   `!` or `\` anywhere, quotes included; redirects only `2>&1`, `2>/dev/null`, `>/dev/null`.
 *   Unquoted `*?[]{}~#()<` never appear.
 * - The command is a bare `curl` or `wget`, or `$PREFIX/bin/<same>` or
 *   `/data/data/com.termux/files/usr/bin/<same>`.
 * - curl: `-s -S -f -i -I --compressed`, `-m`/`--max-time <n>`, `-H <literal>` (not `@…`),
 *   `-A <literal>`, `-X GET|HEAD`, `-o /dev/null`, and exactly one http(s) link. No `-L`.
 * - wget: `-q`, `-O -`, `--spider`, `-T <n>`, `--header <literal>` (not `@…`), one link; it must
 *   print (`-O -`) or only check (`--spider`), never save.
 * - The filter: `jq <literal>` (no `$`, `import`, `include`, `input`, `env`, `get_`, `modulemeta`,
 *   `debug`, `stderr`, `halt`, `input_filename` or `@sh` in it), `head -n <n>`, `tail -n <n>`,
 *   `grep [-i] [-E] <literal>`, `wc -l`; no file arguments.
 * - The link: http(s), ASCII only, no userinfo, `%`, `[`, `]`, `{`, `}` or space; its host as
 *   HttpUrl writes it (lower case), and a host HttpUrl would rewrite (`0x0a000005`) is refused.
 *
 * A covered call runs as [cleanCommandLine] (curl with `-q` first: no curlrc; wget with
 * `--no-config --max-redirect=0`) in a fixed environment with no chat prelude
 * (TermuxTool hostGrantInvocation); GenerationLoop marks it with [HOST_GRANT_KEY].
 */
internal object HostGrantGrammar {

    /** The one tool a host grant may cover, and the keys it may carry. */
    private const val TOOL = "termux_run_command"
    private val ALLOWED_KEYS = setOf("command", "timeout_seconds")

    val TOOLS: Set<String> = setOf(TOOL)

    /** The one host [toolName]'s call reads when it matches the grammar, else null. */
    fun host(toolName: String, inputJson: String): String? {
        if (toolName != TOOL) return null
        val command = commandOf(inputJson) ?: return null
        return commandHost(command)?.first
    }

    /**
     * The command line a covered call runs: curl gets `-q` as its first argument (it then reads no
     * curlrc), wget gets `--no-config --max-redirect=0` (no wgetrc, no redirect to another host).
     * Null when the call is not covered.
     */
    fun cleanCommandLine(toolName: String, inputJson: String): String? {
        if (toolName != TOOL) return null
        val command = commandOf(inputJson)?.trim() ?: return null
        val (_, name) = commandHost(command) ?: return null
        val cut = command.indexOf(' ').takeIf { it > 0 } ?: return null
        val inserted = if (name == "curl") " -q" else " --no-config --max-redirect=0"
        return command.substring(0, cut) + inserted + command.substring(cut)
    }

    private fun commandOf(inputJson: String): String? {
        val obj = try {
            Json.parseToJsonElement(inputJson.ifBlank { "{}" }) as? JsonObject
        } catch (e: Exception) {
            android.util.Log.w("HostGrantGrammar", "unreadable arguments for $TOOL", e)
            null
        } ?: return null
        if (!ALLOWED_KEYS.containsAll(obj.keys)) return null
        return (obj["command"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    }

    /** A word as the shell sees it after quote removal; [quoted] when it starts inside quotes (a literal, never an option). */
    private data class Word(val text: String, val quoted: Boolean)

    private sealed interface Token {
        data class W(val word: Word) : Token
        data object Pipe : Token
        data object Redirect : Token
    }

    /** Characters that may stand unquoted in a word. */
    private fun plain(c: Char) = c.isLetterOrDigit() || c in "-_./:=,@%+^"

    /**
     * [command] split the way the shell would, for the grammar's small subset: null on anything
     * else (a quote left open, an unquoted special character, a newline or tab, a `!` or `\`
     * anywhere, a redirect it doesn't allow).
     */
    private fun tokens(command: String): List<Token>? {
        if (command.any { it == '!' || it == '\\' || it == '\t' || it == '\n' || it == '\r' }) return null
        val out = ArrayList<Token>()
        val word = StringBuilder()
        var quoted = false
        var started = false
        fun end() {
            if (started) out += Token.W(Word(word.toString(), quoted))
            word.clear()
            quoted = false
            started = false
        }
        var i = 0
        while (i < command.length) {
            val c = command[i]
            when {
                c == ' ' -> end()
                c == '\'' -> {
                    val close = command.indexOf('\'', i + 1)
                    if (close < 0) return null
                    word.append(command, i + 1, close)
                    if (!started) quoted = true
                    started = true
                    i = close
                }
                c == '"' -> {
                    val close = command.indexOf('"', i + 1)
                    if (close < 0) return null
                    val inside = command.substring(i + 1, close)
                    if (inside.any { it == '$' || it == '`' }) return null
                    word.append(inside)
                    if (!started) quoted = true
                    started = true
                    i = close
                }
                c == '|' -> {
                    if (command.getOrNull(i + 1) == '|' || command.getOrNull(i + 1) == '&') return null
                    end()
                    out += Token.Pipe
                }
                c == '>' -> {
                    // Only 2>&1, 2>/dev/null and >/dev/null (a space before /dev/null is fine).
                    val fd = if (started) word.toString().takeIf { it == "2" && !quoted } ?: return null else ""
                    word.clear()
                    started = false
                    if (fd == "2" && command.startsWith(">&1", i)) {
                        i += 3
                    } else {
                        var j = i + 1
                        while (j < command.length && command[j] == ' ') j++
                        if (!command.startsWith("/dev/null", j)) return null
                        i = j + "/dev/null".length
                    }
                    if (i < command.length && command[i] != ' ' && command[i] != '|') return null
                    out += Token.Redirect
                    continue
                }
                c == '$' && !started && command.startsWith("\$PREFIX/bin/", i) -> {
                    word.append("\$PREFIX/bin/")
                    started = true
                    i += "\$PREFIX/bin/".length
                    continue
                }
                plain(c) -> {
                    word.append(c)
                    started = true
                }
                else -> return null
            }
            i++
        }
        end()
        return out
    }

    // Matched against command words, never a path the app opens.
    @android.annotation.SuppressLint("SdCardPath")
    private val TERMUX_BIN = listOf("\$PREFIX/bin/", "/data/data/com.termux/files/usr/bin/")

    /** The command [word] names, when it is a bare name or a Termux bin path; else null. */
    private fun commandName(word: Word): String? {
        if (word.quoted) return null
        val text = word.text
        val name = TERMUX_BIN.firstOrNull { text.startsWith(it) }?.let { text.removePrefix(it) } ?: text
        return name.takeIf { it.isNotEmpty() && '/' !in name && '$' !in name }
    }

    /** The host [command] reads and its command's name (curl or wget), when it matches the grammar. */
    private fun commandHost(command: String): Pair<String, String>? {
        val tokens = tokens(command) ?: return null
        val parts = ArrayList<MutableList<Word>>().apply { add(ArrayList()) }
        for (token in tokens) {
            when (token) {
                Token.Pipe -> parts.add(ArrayList())
                Token.Redirect -> if (parts.last().isEmpty()) return null
                is Token.W -> parts.last() += token.word
            }
        }
        if (parts.size > 2 || parts.any { it.isEmpty() }) return null
        // `$PREFIX/bin/` only as the command itself.
        if (parts.flatten().drop(1).any { it.text.startsWith("\$PREFIX") }) return null
        val words = parts[0]
        val name = commandName(words[0]) ?: return null
        val host = when (name) {
            "curl" -> curlHost(words.drop(1))
            "wget" -> wgetHost(words.drop(1))
            else -> null
        } ?: return null
        if (parts.size == 2 && !filterOk(parts[1])) return null
        return host to name
    }

    private val NUMBER = Regex("""\d{1,6}(\.\d{1,3})?""")
    private val COUNT = Regex("""\d{1,5}""")
    private val READ_METHODS = setOf("GET", "HEAD")

    /** A header or user agent written out: no file (`@…`), no line break. */
    private fun literalValue(word: Word) = !word.text.startsWith("@") && '\n' !in word.text && '\r' !in word.text

    private fun curlHost(args: List<Word>): String? {
        val links = ArrayList<Word>()
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            val text = arg.text
            fun value(): Word? = args.getOrNull(++i)
            when {
                arg.quoted -> links += arg
                text == "--compressed" -> Unit
                text == "--max-time" -> if (value()?.text?.matches(NUMBER) != true) return null
                text.startsWith("--max-time=") -> if (!text.removePrefix("--max-time=").matches(NUMBER)) return null
                text.startsWith("--") -> return null
                text.startsWith("-") && text.length > 1 -> {
                    val letters = text.drop(1)
                    for ((k, c) in letters.withIndex()) {
                        if (c in "sSfiI") continue
                        val glued = letters.substring(k + 1)
                        val v = if (glued.isNotEmpty()) Word(glued, false) else value() ?: return null
                        val ok = when (c) {
                            'm' -> v.text.matches(NUMBER)
                            'H', 'A' -> literalValue(v)
                            'X' -> v.text in READ_METHODS
                            'o' -> v.text == "/dev/null"
                            else -> false
                        }
                        if (!ok) return null
                        break
                    }
                }
                else -> links += arg
            }
            i++
        }
        return links.singleOrNull()?.let { linkHost(it.text) }
    }

    private fun wgetHost(args: List<Word>): String? {
        val links = ArrayList<Word>()
        var toStdout = false
        var spider = false
        var i = 0
        while (i < args.size) {
            val arg = args[i]
            val text = arg.text
            fun value(): Word? = args.getOrNull(++i)
            when {
                arg.quoted -> links += arg
                text == "--spider" -> spider = true
                text == "--header" -> if (!literalValue(value() ?: return null)) return null
                text.startsWith("--header=") -> if (!literalValue(Word(text.removePrefix("--header="), false))) return null
                text.startsWith("--") -> return null
                text.startsWith("-") && text.length > 1 -> {
                    val letters = text.drop(1)
                    for ((k, c) in letters.withIndex()) {
                        if (c == 'q') continue
                        val glued = letters.substring(k + 1)
                        val v = if (glued.isNotEmpty()) Word(glued, false) else value() ?: return null
                        when (c) {
                            'O' -> if (v.text == "-") toStdout = true else return null
                            'T' -> if (!v.text.matches(NUMBER)) return null
                            else -> return null
                        }
                        break
                    }
                }
                else -> links += arg
            }
            i++
        }
        if (!toStdout && !spider) return null
        return links.singleOrNull()?.let { linkHost(it.text) }
    }

    /** jq can read files and the environment; a program naming any of these asks (fix round 2). */
    private val JQ_REFUSED = listOf(
        "\$", "import", "include", "input", "env", "get_", "modulemeta", "debug", "stderr", "halt", "input_filename", "@sh",
    )

    private fun filterOk(words: List<Word>): Boolean {
        val name = commandName(words[0])?.takeIf { '/' !in words[0].text } ?: return false
        val args = words.drop(1)
        return when (name) {
            "jq" -> args.size == 1 && !args[0].text.startsWith("-") && JQ_REFUSED.none { it in args[0].text }
            "head", "tail" -> args.size == 2 && args[0].text == "-n" && !args[0].quoted && args[1].text.matches(COUNT)
            "wc" -> args.size == 1 && args[0].text == "-l" && !args[0].quoted
            "grep" -> {
                val options = args.dropLast(1)
                args.isNotEmpty() && !args.last().text.startsWith("-") &&
                    options.all { !it.quoted && it.text.length > 1 && it.text.startsWith("-") && it.text.drop(1).all { c -> c == 'i' || c == 'E' } }
            }
            else -> false
        }
    }

    /**
     * [link]'s host when it is an ASCII http(s) link curl and HttpUrl read the same way: no
     * userinfo, escape, glob (`[`, `]`, `{`, `}`) or space in it; the host as HttpUrl writes it,
     * and a host it would rewrite (`0x0a000005`, upper case aside) is refused, so an IP matches only as written.
     */
    private fun linkHost(link: String): String? {
        if (link.any { it.code >= 128 || it in "[]{}" || it.isWhitespace() || it.isISOControl() }) return null
        val scheme = link.substringBefore("://", "").lowercase()
        if (scheme != "http" && scheme != "https") return null
        val authority = link.substringAfter("://").takeWhile { it != '/' && it != '?' && it != '#' }
        if (authority.isEmpty() || authority.any { it == '@' || it == '%' }) return null
        val host = ("https://$authority/".toHttpUrlOrNull()?.host ?: return null).trimEnd('.')
        val written = authority.substringBefore(':').lowercase().trimEnd('.')
        if (host.isEmpty() || written != host) return null
        return host
    }
}
