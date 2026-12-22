package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets
import me.rerere.rikkahub.data.ai.tools.isIrreversibleTool
import me.rerere.rikkahub.data.ai.tools.local.webFetchKeyNames
import me.rerere.rikkahub.data.ai.tools.local.webFetchMethod
import me.rerere.rikkahub.data.ai.tools.local.webFetchWrites
import me.rerere.rikkahub.utils.SecretRedaction
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * U2 - what an approval asks, as one plain sentence: the verb, what it acts on, and whether it can
 * be taken back. The card, the notification and Telegram say the same words.
 */
data class ApprovalSentence(
    /** "Tap “Send” in WhatsApp", "Send an SMS to +994 50 123 45 67: “On my way”". No question mark. */
    val text: String,
    /** Up to three of the call's own arguments on one line, when the sentence does not say them already. */
    val keyArgs: String?,
    /** It sends, pays or deletes something: the owner can't take it back. */
    val irreversible: Boolean,
    /**
     * U1 - the card shows the whole call: every argument short and plain, and words that name all
     * that matters (a file write's content or a job's prompt is not in its sentence).
     */
    val complete: Boolean = false,
    /**
     * The arguments [text] shows as they are, by name. The card lists every other one under its
     * sentence (see [wholeArguments]), so nothing it leaves out is silent.
     */
    val says: Set<String> = emptySet(),
)

/** What a screen call points at, read off the live screen when it asked: the control's words and the app's name. */
data class ApprovalTarget(val label: String?, val appLabel: String?)

/** A card's sentence, and whether everything it reads from the phone is in it yet. */
data class CardSentence(val sentence: ApprovalSentence, val ready: Boolean)

/**
 * Calendar calls' sentences already read, by the whole call (id, tool and exact input): a waiting
 * card is drawn again and again, and call ids alone repeat across chats and turns.
 */
private val calendarSentences: MutableMap<String, ApprovalSentence> = java.util.Collections.synchronizedMap(
    object : LinkedHashMap<String, ApprovalSentence>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ApprovalSentence>?) = size > CACHED_CALENDAR_SENTENCES
    },
)

private const val CACHED_CALENDAR_SENTENCES = 32

/**
 * The sentence an approval card asks in. A calendar call's names the event, read from the phone's
 * calendar: that read runs on the IO dispatcher, once per call (its id, tool and exact input), and
 * until it is done the card shows the call as given (the event id) with [CardSentence.ready] false.
 * Any other call's sentence is ready at once.
 */
@Composable
fun rememberCardSentence(tool: me.rerere.ai.ui.UIMessagePart.Tool): CardSentence {
    val context = LocalContext.current.applicationContext
    if (!tool.toolName.startsWith("calendar_")) {
        return remember(tool) { CardSentence(me.rerere.rikkahub.service.approvalSentenceFor(context, tool), ready = true) }
    }
    val call = "${tool.toolCallId}\u0000${tool.toolName}\u0000${tool.input}"
    // A new call in the same place starts from its own state, never the last call's.
    return key(call) {
        val card by produceState(
            initialValue = calendarSentences[call]?.let { CardSentence(it, ready = true) }
                ?: CardSentence(approvalSentence(tool.toolName, tool.inputAsJson()), ready = false),
            call,
        ) {
            if (value.ready) return@produceState
            val read = withContext(Dispatchers.IO) { me.rerere.rikkahub.service.approvalSentenceFor(context, tool) }
            calendarSentences[call] = read
            value = CardSentence(read, ready = true)
        }
        card
    }
}

fun approvalSentence(
    toolName: String,
    args: JsonElement?,
    target: ApprovalTarget? = null,
    /** His default Telegram chat id, when known: a send there reads like one to himself. */
    ownTelegramChat: String? = null,
    /** A calendar edit's event (or new event) and its calendar, read before he answers. */
    calendar: me.rerere.rikkahub.data.ai.tools.local.CalendarCallSummary? = null,
): ApprovalSentence {
    val obj = args as? JsonObject
    // Which arguments the sentence is made of: [read] ones count as said when their text stands in
    // it, [worded] ones when it says them in other words ("Add to ..." for append).
    val read = HashSet<String>()
    val worded = HashSet<String>()
    fun text(key: String): String? =
        (obj?.get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }.also { read += key }
    fun number(key: String): Int? = (obj?.get(key) as? JsonPrimitive)?.doubleOrNull?.toInt().also { read += key }
    fun flag(key: String): Boolean? = (obj?.get(key) as? JsonPrimitive)
        ?.let { it.booleanOrNull ?: it.contentOrNull?.toBooleanStrictOrNull() }.also { worded += key }
    val inApp = target?.appLabel?.takeIf { it.isNotBlank() }?.let { " in $it" }.orEmpty()
    val named = target?.label?.takeIf { it.isNotBlank() }?.let { quoted(it, LABEL_CHARS) }
    val spot = named ?: spotOf(number("x"), number("y"), number("nx"), number("ny")) ?: "the screen"
    // "50% across" is nx in other words, when it is nx that names the spot.
    if (named == null && (number("x") == null || number("y") == null)) worded += listOf("nx", "ny")
    val fromApp = (target?.appLabel ?: notificationPackage(text("notification_key")))?.let { " from $it" }.orEmpty()
    // A send to a chat the model named, unless it is his default chat: the card says so and opens the chat.
    val otherChat = text("chat_id")?.takeIf { toolName == "telegram_send_message" && it != ownTelegramChat }
    val sentence: String? = when (toolName) {
        "tap" -> "Tap $spot$inApp"
        "long_press" -> "Long-press $spot$inApp"
        "click_node" -> "Press ${named ?: text("value")?.let { quoted(it, LABEL_CHARS) } ?: "a control"}$inApp"
        "set_text" -> text("text")?.let { typed ->
            "Type ${quoted(typed, TEXT_CHARS)}" + (named?.let { " into $it" } ?: "") + inApp
        }
        // A press on a page's Send, Pay or Delete names the button and the site.
        in me.rerere.rikkahub.data.ai.tools.local.BROWSER_PRESS_TOOLS -> named?.let { "Press $it$inApp" }
        "swipe" -> "Swipe ${swipeWay(number("start_x"), number("start_y"), number("end_x"), number("end_y"))}$inApp"
        "scroll" -> "Scroll ${text("direction") ?: "the screen"}" +
            (text("until_text")?.let { " until ${quoted(it, LABEL_CHARS)} shows" } ?: "") + inApp
        "launch_app" -> text("package_name")?.let { "Open ${target?.appLabel ?: it}" }
        "open_url", "browser_open" -> text("url")?.let { "Open ${clipped(it, URL_CHARS)}" }
        "send_sms" -> text("recipient")?.let { to ->
            "Send an SMS to $to" + (text("body")?.let { ": ${quoted(it, TEXT_CHARS)}" } ?: "")
        }
        "telegram_send_message" -> "Send a Telegram message" +
            (otherChat?.let { " to chat $it" + if (ownTelegramChat != null) " (not your chat)" else "" } ?: "") +
            (text("text")?.let { ": ${quoted(it, TEXT_CHARS)}" } ?: "")
        "notification_reply" -> "Reply" + (text("text")?.let { " ${quoted(it, TEXT_CHARS)}" } ?: "") + " to a notification$fromApp"
        "notification_action_click" -> "Press " + (text("action_title")?.let { quoted(it, LABEL_CHARS) }
            ?: number("action_index")?.let { "button ${it + 1}" } ?: "a button") + " on a notification$fromApp"
        "schedule_job" -> "Schedule ${text("name")?.let { quoted(it, LABEL_CHARS) } ?: "a job"} to run on its own"
        "delete_job" -> "Delete the scheduled job" + (text("id")?.let { " $it" } ?: "")
        "write_text_file" -> text("path")?.let { path ->
            val adds = flag("append") == true
            val replaces = flag("overwrite") == true
            val where = clipped(path, URL_CHARS)
            when {
                adds -> "Add to $where"
                replaces -> "Replace $where (the old file goes to the trash)"
                else -> "Write $where"
            }
        }
        "download_file" -> text("url")?.let { "Download ${clipped(it, URL_CHARS)}" }
        "web_fetch" -> text("url")?.let { url ->
            // The host a key may go to, after the same normalisation the tool checks it with.
            val parsed = url.toHttpUrlOrNull()
            val host = parsed?.host ?: clipped(url, URL_CHARS)
            val keyNames = webFetchKeyNames(obj)
            val method = webFetchMethod(obj).also { worded += "method" }
            // A plain "https://host" is all in its host; a path, a query, a port or http is not.
            if (parsed != null && url.trimEnd('/') == "https://${parsed.host}") worded += "url"
            // A write names where on the server it lands, with a port that isn't the default one
            // (nas.lan:2375 is its Docker API, not its web UI): "Send DELETE to nas.lan /api/items/42".
            val where = parsed?.let { u ->
                val name = if (':' in u.host) "[${u.host}]" else u.host
                if (u.port != HttpUrl.defaultPort(u.scheme)) "$name:${u.port}" else name
            } ?: host
            val what = if (webFetchWrites(obj)) "Send $method to $where ${clipped(parsed?.encodedPath ?: "/", PATH_CHARS)}" else "$method $host"
            what + when (keyNames.size) {
                0 -> ""
                1 -> " — uses key ${keyNames.single()}"
                else -> " — uses keys ${keyNames.joinToString(", ")}"
            }
        }
        "share" -> "Share ${
            text("text")?.let { quoted(it, TEXT_CHARS) } ?: text("url")?.let { clipped(it, URL_CHARS) } ?: "something"
        } with another app"
        "ssh_exec" -> text("command")?.let { "Run ${quoted(it, TEXT_CHARS)}" + (text("host")?.let { host -> " on $host" } ?: "") }
        "workspace_shell" -> text("command")?.let { "Run ${quoted(it, TEXT_CHARS)}" }
        "global_action" -> text("action")?.let { "Press ${it.lowercase().replace('_', ' ')}" }.also { worded += "action" }
        "take_screenshot" -> "Take a screenshot$inApp"
        "read_window_tree" -> "Read what is on the screen$inApp"
        "get_location" -> "Share your precise location"
        // His calendar: the event by its title, time and calendar, never only an id.
        "calendar_delete_event" -> calendar?.title?.let { title ->
            "Delete ${eventName(title)}" + (calendar.time?.let { " $it" } ?: "") + (calendar.calendar?.let { " from $it" } ?: "")
        }
        "calendar_update_event" -> calendar?.title?.let { title ->
            val changes = listOfNotNull(
                text("title")?.let { "title ${quoted(it, LABEL_CHARS)}" },
                text("start")?.let { raw -> "start ${calendarArgTime(raw)}" }.also { worded += "start" },
                text("end")?.let { raw -> "end ${calendarArgTime(raw)}" }.also { worded += "end" },
                text("location")?.let { "place ${quoted(it, LABEL_CHARS)}" },
                text("description")?.let { "notes ${quoted(it, NOTES_CHARS)}" },
            )
            val shape = flag("all_day")?.let { if (it) "all day" else "timed" }
            "Change ${eventName(title)}" + (calendar.time?.let { " $it" } ?: "") +
                (calendar.calendar?.let { " in $it" } ?: "") + (if (changes.isEmpty()) "" else ": new " + changes.joinToString(", ")) +
                (shape?.let { (if (changes.isEmpty()) ": " else ", ") + it } ?: "")
        }
        // A paid video or edit names the photo it uses by its file name, and the prompt.
        "generate_video" -> text("prompt")?.let { prompt ->
            text("image_path")?.let { "Animate ${fileName(it)} into a video: ${quoted(prompt, TEXT_CHARS)}" }
                ?: "Make a video: ${quoted(prompt, TEXT_CHARS)}"
        }
        "edit_image" -> (obj?.get("source_image_paths") as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            ?.takeIf { it.isNotEmpty() }
            ?.let { paths ->
                "Edit ${fileName(paths.first())}" + (if (paths.size > 1) " and ${paths.size - 1} more" else "") +
                    (text("prompt")?.let { ": ${quoted(it, TEXT_CHARS)}" } ?: "")
            }
        "calendar_add_event" -> text("title")?.let { title ->
            "Add ${quoted(title, LABEL_CHARS)}" + (calendar?.time?.let { " $it" } ?: text("start")?.let { " $it" } ?: "") +
                (calendar?.calendar?.let { " to $it" } ?: "")
        }
        else -> null
    }
    val irreversible = isIrreversibleTool(toolName) || target?.label?.let(SensitiveTargets::classify) != null ||
        (toolName == "web_fetch" && webFetchWrites(obj))
    val plain = obj?.values.orEmpty().all { v -> v is JsonPrimitive && (v.contentOrNull?.length ?: 0) <= ARG_CHARS }
    // An update card names each change it carries; one it can't name (notes cleared, an argument it
    // doesn't know) keeps it from being answered anywhere but the chat.
    val unnamedChange = toolName == "calendar_update_event" && obj?.keys.orEmpty().any { key ->
        when (key) {
            "event_id", "calendar" -> false
            "all_day" -> flag("all_day") == null
            "title", "start", "end", "location", "description" -> text(key) == null
            else -> true
        }
    }
    return if (sentence != null) {
        val says = obj?.keys.orEmpty().filterTo(HashSet()) { key ->
            key in worded || (key in read && wordsAt(sentence, (obj?.get(key) as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()) >= 0)
        }
        ApprovalSentence(
            sentence,
            null,
            irreversible,
            complete = plain && toolName !in PARTLY_SAID && otherChat == null && !unnamedChange,
            says = says,
        )
    } else {
        ApprovalSentence(
            humanToolName(toolName),
            keyArgsLine(obj),
            irreversible,
            complete = plain && (obj?.size ?: 0) <= MAX_KEY_ARGS,
        )
    }
}

/** An event as the card names it: its title in quotes, or "an untitled event". */
private fun eventName(title: String): String = if (title.isBlank()) "an untitled event" else quoted(title, LABEL_CHARS)

/** A calendar argument's time as the card shows it ("Thu 4 Dec 15:00"), or the text as given when it can't be read. */
private fun calendarArgTime(raw: String): String = try {
    val zone = java.time.ZoneId.systemDefault()
    me.rerere.rikkahub.data.ai.tools.local.cardTime(
        me.rerere.rikkahub.data.ai.tools.local.parseCalendarTime(raw, zone).toInstant().toEpochMilli(),
        allDay = false,
        zone = zone,
    )
} catch (e: IllegalStateException) {
    clipped(raw, LABEL_CHARS)
}

/** The app a notification key ("0|com.whatsapp|1|tag|uid") belongs to: its second field, when it looks like a package. */
internal fun notificationPackage(key: String?) = key?.split('|')?.getOrNull(1)?.takeIf { '.' in it }

/**
 * Sentences that leave out an argument that matters: the file's content, the job's prompt, ssh's
 * stdin, a fetch's path, headers and body.
 */
private val PARTLY_SAID = setOf("write_text_file", "schedule_job", "ssh_exec", "web_fetch", "generate_video", "edit_image")

private fun spotOf(x: Int?, y: Int?, nx: Int?, ny: Int?): String? = when {
    x != null && y != null -> "the point $x, $y"
    nx != null && ny != null -> "a point ${nx / 10}% across and ${ny / 10}% down"
    else -> null
}

private fun swipeWay(x1: Int?, y1: Int?, x2: Int?, y2: Int?): String {
    if (x1 == null || y1 == null || x2 == null || y2 == null) return "on the screen"
    val dx = x2 - x1
    val dy = y2 - y1
    return if (kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
        if (dx < 0) "left" else "right"
    } else {
        if (dy < 0) "up" else "down"
    }
}

/** The arguments [keyArgsLine] has room for: the first few plain ones that are not empty. */
internal fun lineArguments(safe: JsonObject): Map<String, String> =
    safe.entries
        .mapNotNull { (key, value) ->
            (value as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { key to it }
        }
        .take(MAX_KEY_ARGS)
        .toMap()

/** Up to three plain arguments as "key: value", secrets masked, long names and values cut. */
private fun keyArgsLine(obj: JsonObject?): String? {
    val safe = obj?.let(SecretRedaction::redact) as? JsonObject ?: return null
    return lineArguments(safe).entries
        .joinToString(" · ") { (key, value) -> "${clipped(key.replace('_', ' '), ARG_CHARS)}: ${clipped(value, ARG_CHARS)}" }
        .ifEmpty { null }
}

/** Where [text] shows [value] as whole words, in any case; -1 when it does not. */
internal fun wordsAt(text: String, value: String): Int {
    if (value.isEmpty()) return -1
    fun joins(outside: Char?, inside: Char) = outside != null && outside.isLetterOrDigit() && inside.isLetterOrDigit()
    var at = text.indexOf(value, ignoreCase = true)
    while (at >= 0) {
        if (!joins(text.getOrNull(at - 1), value.first()) && !joins(text.getOrNull(at + value.length), value.last())) return at
        at = text.indexOf(value, at + 1, ignoreCase = true)
    }
    return -1
}

private fun quoted(text: String, max: Int): String = "“" + clipped(text, max) + "”"

/** A file by its name, quoted; a long name is cut from the front so its end and extension stay. */
private fun fileName(path: String): String {
    val name = path.trimEnd('/').substringAfterLast('/').ifEmpty { path }
    return "“" + (if (name.length <= LABEL_CHARS) name else "…" + name.takeLast(LABEL_CHARS - 1)) + "”"
}

private fun clipped(text: String, max: Int): String {
    val flat = text.replace(WHITESPACE, " ").trim()
    return if (flat.length <= max) flat else flat.take(max - 1).trimEnd() + "…"
}

private val WHITESPACE = Regex("\\s+")
private const val LABEL_CHARS = 40
private const val TEXT_CHARS = 80
private const val NOTES_CHARS = 60
private const val URL_CHARS = 60
private const val PATH_CHARS = 40
private const val ARG_CHARS = 40
private const val MAX_KEY_ARGS = 3
