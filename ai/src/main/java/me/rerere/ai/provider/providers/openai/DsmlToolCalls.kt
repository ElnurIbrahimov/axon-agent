package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/*
 * DeepSeek's tool-call markup, "DSML". DeepSeek models write their tool calls as text and the
 * server turns that text into `tool_calls`. Sometimes the server-side parse misses and the markup
 * reaches us in `content` (or `reasoning_content`): the user sees raw tags and the tool never runs.
 *
 * The V4.1 format, from encoding/README.md and encoding/encoding.py of
 * huggingface.co/deepseek-ai/DeepSeek-V4.1-Flash-1017:
 *
 *     <｜DSML｜ calls>
 *     <｜DSML｜ invoke name="use_skill">
 *     <｜DSML｜ parameter name="name" string="true">agent-core</｜DSML｜ parameter>
 *     <｜DSML｜ parameter name="count" string="false">5</｜DSML｜ parameter>
 *     </｜DSML｜ invoke>
 *     </｜DSML｜ calls>
 *
 * The bar is U+FF5C. V4 named the block `tool_calls` and V3.2 `function_calls`, with no space after
 * the token. A `string="true"` value is the string itself, verbatim; `string="false"` means JSON.
 * Leaked copies have also shown ASCII bars (`<||DSML||tool_calls>`, DeepSeek-V4-Pro discussion
 * 209 on Hugging Face), so the bars, how many there are and the spaces around them are matched
 * loosely. The word "DSML" alone, without the `<` and the bars, is ordinary text.
 */

/** One tool call recovered from DSML markup. [argumentsJson] is a JSON object. */
internal data class DsmlToolCall(val name: String, val argumentsJson: String)

/** What [DsmlStreamFilter] lets through, in order: text to show, and calls to run. */
internal sealed interface DsmlPiece {
    data class Text(val text: String) : DsmlPiece
    data class Call(val call: DsmlToolCall) : DsmlPiece
}

internal fun List<DsmlPiece>.dsmlText(): String =
    filterIsInstance<DsmlPiece.Text>().joinToString("") { it.text }

internal fun List<DsmlPiece>.dsmlCalls(): List<DsmlToolCall> =
    filterIsInstance<DsmlPiece.Call>().map { it.call }

/** Ids for recovered calls: one scope per request (see the decoder's syntheticIdScope); no ':'. */
internal fun dsmlCallId(scope: String, index: Int): String = "call_dsml_${scope}_$index"

internal fun isDsmlCallId(id: String): Boolean = id.startsWith("call_dsml_")

/**
 * Calls written inside the reasoning run only when the reply has no other call and no answer
 * text. That is a model that went straight from thinking to its call without closing the thinking;
 * a call drafted in the thinking next to a real answer was not meant to run.
 */
internal fun shouldRunReasoningDsmlCalls(otherCalls: Boolean, answerText: Boolean): Boolean =
    !otherCalls && !answerText

/** A recovered call ends the turn the way a native one does. */
internal fun dsmlAwareFinishReason(reason: String?, message: UIMessage): String? =
    if (reason == "stop" && message.parts.any { it is UIMessagePart.Tool && isDsmlCallId(it.toolCallId) }) {
        "tool_calls"
    } else {
        reason
    }

internal class DsmlRecovered(val content: String, val reasoning: String?, val calls: List<DsmlToolCall>)

/**
 * Replies saved before the filter existed still hold DeepSeek's raw tool markup: [text] without it,
 * for display only (nothing runs). Text that merely mentions DSML is returned as it is.
 */
fun stripDsmlMarkup(text: String): String =
    if (!text.contains("DSML")) text else DsmlStreamFilter().run { feed(text) + flush() }.dsmlText()

/** The non-streaming form: [content] and [reasoning] without their markup, and the calls to run. */
internal fun recoverDsmlToolCalls(content: String, reasoning: String?, hasNativeToolCalls: Boolean): DsmlRecovered {
    val contentPieces = DsmlStreamFilter().run { feed(content) + flush() }
    val reasoningPieces = reasoning?.let { text -> DsmlStreamFilter().run { feed(text) + flush() } }.orEmpty()
    val text = contentPieces.dsmlText()
    val contentCalls = contentPieces.dsmlCalls()
    val reasoningCalls = reasoningPieces.dsmlCalls()
    val calls = if (
        reasoningCalls.isNotEmpty() &&
        shouldRunReasoningDsmlCalls(otherCalls = hasNativeToolCalls || contentCalls.isNotEmpty(), answerText = text.isNotBlank())
    ) {
        contentCalls + reasoningCalls
    } else {
        contentCalls
    }
    return DsmlRecovered(text, reasoning?.let { reasoningPieces.dsmlText() }, calls)
}

/**
 * Holds DSML markup back from one streamed text channel. [feed] returns what may be shown now and
 * the calls of every block that finished; a possible tag start cut by a chunk boundary (even
 * mid-token) waits for the next delta. [flush] ends the stream: a held tag start that never became
 * DSML is text after all, and a block that never closed is dropped, its finished invokes still run.
 * One instance per channel per stream.
 */
internal class DsmlStreamFilter {
    private val buffer = StringBuilder()
    private var inBlock = false

    /** Index just past the opening tag's '>', or -1 while that tag is still arriving. */
    private var openerEnd = -1
    private var closeTag: Regex? = null
    private var closeLookback = 0

    /** Where the next '>' or closing-tag search starts, so a long block is not rescanned per delta. */
    private var searchFrom = 0

    /** Something is held back: a possible tag start, or an open block. */
    val holding: Boolean get() = buffer.isNotEmpty()

    fun feed(delta: String): List<DsmlPiece> {
        if (delta.isEmpty()) return emptyList()
        buffer.append(delta)
        return drain(endOfStream = false)
    }

    fun flush(): List<DsmlPiece> = drain(endOfStream = true)

    private fun drain(endOfStream: Boolean): List<DsmlPiece> {
        val out = ArrayList<DsmlPiece>()
        val text = StringBuilder()
        fun emitText() {
            if (text.isNotEmpty()) {
                out += DsmlPiece.Text(text.toString())
                text.setLength(0)
            }
        }
        while (buffer.isNotEmpty()) {
            if (!inBlock) {
                var at = buffer.indexOf("<")
                var verdict = NO_MATCH
                while (at >= 0) {
                    verdict = dsmlTagStart(buffer, at)
                    if (verdict != NO_MATCH) break
                    at = buffer.indexOf("<", at + 1)
                }
                if (at < 0 || (verdict == NEED_MORE && endOfStream)) {
                    // No tag here, or a tag start the stream never finished: it is all text.
                    text.append(buffer)
                    buffer.setLength(0)
                    break
                }
                text.append(buffer, 0, at)
                buffer.delete(0, at)
                // A possible tag start cut by the chunk boundary: wait for the next delta.
                if (verdict == NEED_MORE) break
                inBlock = true
                openerEnd = -1
                closeTag = null
                searchFrom = 0
            }
            if (openerEnd < 0) {
                val gt = buffer.indexOf(">", searchFrom)
                if (gt < 0) {
                    if (endOfStream) {
                        buffer.setLength(0)
                        inBlock = false
                        break
                    }
                    searchFrom = buffer.length
                    break
                }
                val head = TAG_HEAD.find(buffer.substring(0, gt + 1))
                val name = head?.groupValues?.get(2).orEmpty()
                if (head == null || head.groupValues[1] == "/" || name.isEmpty()) {
                    // A stray closing tag, or a tag with no name: drop just the tag.
                    buffer.delete(0, gt + 1)
                    inBlock = false
                    continue
                }
                openerEnd = gt + 1
                closeTag = closeTagFor(name)
                closeLookback = CLOSE_LOOKBACK + name.length
                searchFrom = openerEnd
            }
            val close = closeTag?.find(buffer, searchFrom)
            if (close == null) {
                if (endOfStream) {
                    // The block never closed: run the invokes that did finish, show none of it.
                    emitText()
                    parseDsmlInvokes(buffer).forEach { out += DsmlPiece.Call(it) }
                    buffer.setLength(0)
                    inBlock = false
                    break
                }
                searchFrom = maxOf(openerEnd, buffer.length - closeLookback)
                break
            }
            val end = close.range.last + 1
            emitText()
            parseDsmlInvokes(buffer.subSequence(0, end)).forEach { out += DsmlPiece.Call(it) }
            buffer.delete(0, end)
            inBlock = false
        }
        emitText()
        return out
    }
}

/** Every complete `invoke` in [markup], in order. Unfinished or nameless invokes are skipped. */
internal fun parseDsmlInvokes(markup: CharSequence): List<DsmlToolCall> =
    INVOKE.findAll(markup).mapNotNull { invoke ->
        val name = invoke.groupValues[1].trim()
        if (name.isEmpty()) return@mapNotNull null
        val args = LinkedHashMap<String, JsonElement>()
        PARAMETER.findAll(invoke.groupValues[2]).forEach { parameter ->
            val key = parameter.groupValues[1]
            if (key.isEmpty()) return@forEach
            val raw = parameter.groupValues[3]
            args[key] = if (parameter.groupValues[2].equals("true", ignoreCase = true)) {
                JsonPrimitive(raw)
            } else {
                jsonOrString(raw)
            }
        }
        DsmlToolCall(name, JsonObject(args).toString())
    }.toList()

/** `string="false"` (or no attribute) means JSON; DeepSeek's own encoder treats non-JSON as a string. */
private fun jsonOrString(raw: String): JsonElement {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return JsonPrimitive(raw)
    return try {
        Json.parseToJsonElement(trimmed)
    } catch (notJson: IllegalArgumentException) {
        // A deliberate fallback, not a swallowed failure: the value stays, as the string it is.
        JsonPrimitive(raw)
    }
}

private const val NO_MATCH = -1
private const val NEED_MORE = -2
private const val MAX_GAP = 4
private const val MAX_FENCE = 8

/** Longest closing tag before its name, so a close split across deltas is still found. */
private const val CLOSE_LOOKBACK = 64

private fun Char.isDsmlBar() = this == '|' || this == '｜'

private fun Char.isDsmlGap() = this == ' ' || this == '\t'

private fun skipGap(s: CharSequence, from: Int): Int {
    var i = from
    while (i < s.length && i - from < MAX_GAP && s[i].isDsmlGap()) i++
    return i
}

/**
 * Whether a DSML tag starts at [start] (a '<') in [s]: the index just past the first bar after
 * "DSML" when it does, [NEED_MORE] when [s] ends before that can be decided, [NO_MATCH] otherwise.
 * The hand-written twin of [TAG_HEAD]'s prefix, because a regex cannot say "not yet".
 */
private fun dsmlTagStart(s: CharSequence, start: Int): Int {
    val n = s.length
    var i = skipGap(s, start + 1)
    if (i >= n) return NEED_MORE
    if (s[i] == '/') {
        i = skipGap(s, i + 1)
        if (i >= n) return NEED_MORE
    }
    if (!s[i].isDsmlBar()) return NO_MATCH
    val fenceStart = i
    while (i < n && i - fenceStart < MAX_FENCE && (s[i].isDsmlBar() || s[i].isDsmlGap())) i++
    for (c in "DSML") {
        if (i >= n) return NEED_MORE
        if (s[i] != c) return NO_MATCH
        i++
    }
    i = skipGap(s, i)
    if (i >= n) return NEED_MORE
    return if (s[i].isDsmlBar()) i + 1 else NO_MATCH
}

/** The token between "<" (or "</") and the tag name: "｜DSML｜", "｜DSML｜ ", "||DSML||". */
private const val TOKEN = """[|｜][ \t|｜]{0,7}DSML[ \t]{0,4}[|｜][ \t|｜]{0,7}"""
private const val OPEN = """<[ \t]{0,4}""" + TOKEN
private const val CLOSE = """<[ \t]{0,4}/[ \t]{0,4}""" + TOKEN

/** Group 1 is "/" for a closing tag, group 2 the tag name. */
private val TAG_HEAD = Regex("""^<[ \t]{0,4}(/?)[ \t]{0,4}""" + TOKEN + """([A-Za-z_][A-Za-z0-9_]*)?""")

/** `calls` (V4.1), `tool_calls` (V4) and `function_calls` (V3.2) all wrap a block of invokes. */
private val WRAPPER_NAMES = setOf("calls", "tool_calls", "function_calls")
private val WRAPPER_CLOSE = Regex(CLOSE + """(?:calls|tool_calls|function_calls)[ \t]{0,4}>""")

private fun closeTagFor(name: String): Regex =
    if (name in WRAPPER_NAMES) WRAPPER_CLOSE else Regex(CLOSE + name + """[ \t]{0,4}>""")

private val INVOKE = Regex(
    OPEN + """invoke\s+name\s*=\s*"([^"]*)"[^>]*>(.*?)""" + CLOSE + """invoke[ \t]{0,4}>""",
    RegexOption.DOT_MATCHES_ALL,
)

private val PARAMETER = Regex(
    OPEN + """parameter\s+name\s*=\s*"([^"]*)"(?:\s+string\s*=\s*"([A-Za-z]*)")?[^>]*>(.*?)""" +
        CLOSE + """parameter[ \t]{0,4}>""",
    RegexOption.DOT_MATCHES_ALL,
)
