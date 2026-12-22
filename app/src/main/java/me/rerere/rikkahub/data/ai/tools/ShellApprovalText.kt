package me.rerere.rikkahub.data.ai.tools

import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * What a shell call (Termux, ssh, Shizuku, the workspace) will really do, written out for the
 * person approving it.
 *
 * The approval card, the notification and the web prompt all used to show only the tool's name,
 * so a command steered by a web page was approved unseen. Characters that render as nothing or
 * reorder the line (controls, bidi overrides, zero-width marks, tag characters) are written out
 * as ⟨U+XXXX⟩, so what is shown is what will run.
 */
object ShellApprovalText {
    enum class Kind { COMMAND, WRITE, APPEND, EDIT, SESSION_START, SESSION_SEND }

    data class Body(
        val kind: Kind,
        /** The command, the file content, an edit's replacement text, or the typed input. */
        val text: String,
        /** An edit's text being replaced. */
        val replaced: String? = null,
        /** The file path or session id the call acts on. */
        val target: String? = null,
        val workingDir: String? = null,
        val keys: List<String> = emptyList(),
        /** Session input that is followed by Enter. */
        val pressesEnter: Boolean = false,
        /** How it runs, when that changes what an approval means: "background". */
        val modes: List<String> = emptyList(),
        val lineCount: Int,
        val hiddenCount: Int,
    )

    /** How the notification shade may present a call: its text, and whether it may be approved there. */
    data class ShadeApproval(val text: String, val lineCount: Int, val approveInShade: Boolean)

    // The base lists ShellRisk's shell-tool sets, TOOLS and ToolApprovalDefaults.TASK_SCOPED_GRANTS
    // are built from (with ShellRisk.WORKSPACE_SHELLS). They name nothing from another object:
    // ShellRisk and ToolApprovalDefaults read them while those are being set up, so a reference
    // back would read a field that is not set yet. The functions below run later, so they may read
    // ShellRisk.WORKSPACE_SHELLS; no list here may.

    /** Termux's shells: a one-off command, and a session's start and its typed input. */
    val TERMUX_SHELLS: Set<String> = setOf("termux_run_command", "termux_session_start", "termux_session_send")

    /** Termux's file tools that write or edit a file. */
    val TERMUX_FILE_WRITERS: Set<String> = setOf("termux_write_file", "termux_edit_file")

    /** The remote shells: a command over ssh, to a host given in the call or saved by name. */
    val SSH_SHELLS: Set<String> = setOf("ssh_exec", "ssh_exec_saved")

    /** The shells that run on his phone: Termux's, and Shizuku's (the shell user, no root). */
    val PHONE_SHELL_TOOLS: Set<String> = TERMUX_SHELLS + "shizuku_exec"

    /**
     * The shell tools a task grant covers and the paid intent check reads. The workspace's shells
     * are not here (they have neither), though their card shows the command whole too: [hasBody].
     */
    val TOOLS: Set<String> = PHONE_SHELL_TOOLS + TERMUX_FILE_WRITERS + SSH_SHELLS

    /** Whether the card of [toolName] shows the command, file text or typed input it will run. */
    fun hasBody(toolName: String): Boolean = toolName in TOOLS || toolName in ShellRisk.WORKSPACE_SHELLS

    /**
     * Tools whose approval means nothing unless the person reads what they will do: a shell
     * command, or a read whose path decides whether it asks. None of them may be approved from a
     * surface that cannot show it whole (see [shade]).
     */
    val NEEDS_FULL_VIEW: Set<String>
        get() = ToolApprovalDefaults.TASK_SCOPED_GRANTS + ToolApprovalDefaults.ARGUMENT_SCOPED

    /** A single short line with nothing hidden is the most the shade may approve blind of the app. */
    const val SHADE_MAX_CHARS = 120

    private const val TAG = "ShellApprovalText"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun isHidden(cp: Int): Boolean = when {
        cp == '\n'.code || cp == '\t'.code -> false
        cp < 0x20 || cp == 0x7F || cp in 0x80..0x9F -> true
        cp in 0x202A..0x202E || cp in 0x2066..0x2069 || cp == 0x200E || cp == 0x200F || cp == 0x061C -> true
        cp in 0x200B..0x200D || cp in 0x2060..0x2064 || cp == 0xFEFF || cp == 0x00AD || cp == 0x180E || cp == 0x034F -> true
        cp in 0xFFF9..0xFFFB -> true
        cp in 0xE0000..0xE007F -> true
        else -> false
    }

    /** [text] with every hidden character written out, and how many there were. */
    fun reveal(text: String): Pair<String, Int> {
        var hidden = 0
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (isHidden(cp)) {
                hidden++
                out.append("⟨U+").append(Integer.toHexString(cp).uppercase().padStart(4, '0')).append('⟩')
            } else {
                out.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        return out.toString() to hidden
    }

    fun body(toolName: String, inputJson: String): Body? {
        if (!hasBody(toolName)) return null
        val parsed = try {
            json.parseToJsonElement(inputJson.ifBlank { "{}" })
        } catch (e: Exception) {
            Log.w(TAG, "unreadable arguments for $toolName", e)
            // Unreadable arguments are still what the model sent; show them raw.
            return rawBody(inputJson)
        }
        return body(toolName, parsed)
    }

    fun body(toolName: String, args: JsonElement?): Body? {
        if (!hasBody(toolName)) return null
        val obj = args as? JsonObject ?: return rawBody(args?.toString().orEmpty())
        fun str(key: String) = (obj[key] as? JsonPrimitive)?.contentOrNull
        fun bool(key: String) = (obj[key] as? JsonPrimitive)?.booleanOrNull
        return when (toolName) {
            "termux_run_command" -> {
                val command = str("command")?.takeIf { it.isNotBlank() }
                    ?: listOfNotNull(str("executable"))
                        .plus((obj["arguments"] as? JsonArray).orEmpty().map { quoteArg((it as? JsonPrimitive)?.contentOrNull ?: it.toString()) })
                        .joinToString(" ")
                build(
                    Kind.COMMAND,
                    command,
                    workingDir = str("working_dir")?.takeIf { it.isNotBlank() },
                    modes = listOfNotNull("background".takeIf { bool("background") == true }),
                )
            }
            in ShellRisk.WORKSPACE_SHELLS -> build(
                Kind.COMMAND,
                str("command").orEmpty(),
                workingDir = str("cwd")?.takeIf { it.isNotBlank() },
                modes = listOfNotNull("background".takeIf { toolName == "workspace_run_background" }),
            )
            "shizuku_exec" -> build(Kind.COMMAND, str("command").orEmpty(), target = "Shizuku")
            "ssh_exec", "ssh_exec_saved" -> {
                val stdin = str("stdin")?.takeIf { it.isNotEmpty() }
                build(
                    Kind.COMMAND,
                    str("command").orEmpty() + (stdin?.let { "\n# stdin:\n$it" } ?: ""),
                    target = str("name") ?: listOfNotNull(str("user"), str("host")).joinToString("@").ifBlank { null },
                    modes = listOfNotNull("background".takeIf { bool("background") == true }),
                )
            }
            "termux_write_file" -> build(
                if (bool("append") == true) Kind.APPEND else Kind.WRITE,
                str("text").orEmpty(),
                target = str("path"),
            )
            "termux_edit_file" -> build(Kind.EDIT, str("new_text").orEmpty(), replaced = str("old_text").orEmpty(), target = str("path"))
            "termux_session_start" -> build(Kind.SESSION_START, str("command").orEmpty(), target = str("name"))
            "termux_session_send" -> build(
                Kind.SESSION_SEND,
                str("input").orEmpty(),
                target = str("session_id"),
                keys = (obj["keys"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                pressesEnter = bool("enter") != false && !str("input").isNullOrEmpty(),
            )
            else -> null
        }
    }

    /**
     * The shade may approve only a single short line with nothing hidden, run plainly in Termux's
     * home or the workspace's own folder; anything more (another working folder, a background or
     * remote run, a file) opens the app.
     */
    fun shade(toolName: String, inputJson: String): ShadeApproval? {
        val body = body(toolName, inputJson) ?: return null
        val singleShort = body.lineCount <= 1 && body.text.length <= SHADE_MAX_CHARS && body.hiddenCount == 0
        val approvable = singleShort && body.replaced == null && body.keys.isEmpty() &&
            body.workingDir == null && body.modes.isEmpty() && body.target == null &&
            (toolName in TERMUX_SHELLS || toolName in ShellRisk.WORKSPACE_SHELLS) &&
            ShellRisk.assess(toolName, inputJson).isEmpty()
        return ShadeApproval(body.text, body.lineCount, approvable)
    }

    /**
     * Whether a surface that shows only a line of text (the notification shade, the web phone
     * prompt) may approve this call. A tool that is neither in [NEEDS_FULL_VIEW] nor a workspace
     * shell keeps its old rule.
     */
    fun approvableOutsideApp(toolName: String, inputJson: String): Boolean =
        (toolName !in NEEDS_FULL_VIEW && toolName !in ShellRisk.WORKSPACE_SHELLS) ||
            shade(toolName, inputJson)?.approveInShade == true

    private fun rawBody(raw: String): Body = build(Kind.COMMAND, raw)

    private fun build(
        kind: Kind,
        text: String,
        replaced: String? = null,
        target: String? = null,
        workingDir: String? = null,
        keys: List<String> = emptyList(),
        pressesEnter: Boolean = false,
        modes: List<String> = emptyList(),
    ): Body {
        val (shown, hiddenText) = reveal(text)
        val (shownReplaced, hiddenReplaced) = replaced?.let { reveal(it) } ?: (null to 0)
        val (shownTarget, hiddenTarget) = target?.let { reveal(it) } ?: (null to 0)
        val (shownDir, hiddenDir) = workingDir?.let { reveal(it) } ?: (null to 0)
        val shownKeys = keys.map { reveal(it).first }
        val hiddenKeys = keys.sumOf { reveal(it).second }
        return Body(
            kind = kind,
            text = shown,
            replaced = shownReplaced,
            target = shownTarget,
            workingDir = shownDir,
            keys = shownKeys,
            pressesEnter = pressesEnter,
            modes = modes,
            lineCount = if (text.isEmpty()) 0 else text.trimEnd('\n').count { it == '\n' } + 1,
            hiddenCount = hiddenText + hiddenReplaced + hiddenTarget + hiddenDir + hiddenKeys,
        )
    }

    private val PLAIN_ARG = Regex("[A-Za-z0-9_./:=@%+,-]+")

    /** An argument as a shell would need it written, so `rm` with a spaced path reads as one path. */
    internal fun quoteArg(arg: String): String =
        if (arg.isNotEmpty() && PLAIN_ARG.matches(arg)) arg else "'" + arg.replace("'", "'\\''") + "'"
}
