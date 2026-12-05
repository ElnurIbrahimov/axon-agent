package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * Deferred tool loading (tool-search round) - exposure logic for assistants that opt in.
 *
 * When [me.rerere.rikkahub.data.model.Assistant.toolSearchEnabled] is on, the model sees a
 * curated core set plus the `tool_search` meta-tool; every other tool is discoverable by
 * search and ACTIVATED for the remainder of the turn. This is presentation-only: execution
 * still resolves against the exposed list, and any tool with an unexecuted call in the last
 * message is force-included so approval/resume flows can always execute what the model has
 * already called.
 *
 * The toggle is ON by default (Assistant.toolSearchEnabled, and the owner-round migration);
 * with it OFF none of this code runs and the tool array is the full assembled list.
 */

/** Name of the meta-tool that discovers and activates deferred tools. */
internal const val TOOL_SEARCH_NAME = "tool_search"

/**
 * F5 - the tools a conversation has already activated, read from the conversation itself:
 * every tool it called and every tool a `tool_search` made available, in the messages the
 * request still carries (a compaction summary drops the older ones, which is the only time the
 * set shrinks). The tools array goes out before the system prompt and every message, so any
 * change to it re-reads the whole request at full price; an in-memory, 12-entry,
 * eldest-evicted cache used to forget activations on a process restart and evict them on its
 * own, changing the array for no reason. Core names are not listed (they are always there).
 */
internal fun activationsFromHistory(messages: List<UIMessage>, limit: Int = MAX_ACTIVATED_TOOLS): Set<String> {
    val names = LinkedHashSet<String>()
    // Each use moves the name to the end, so the set runs least recently used first: the order
    // tool_search puts tools away in when the toolbox is full.
    fun use(name: String) {
        names.remove(name)
        names += name
    }
    messages.forEach { message ->
        message.parts.filterIsInstance<UIMessagePart.Tool>().forEach { tool ->
            if (tool.toolName == TOOL_SEARCH_NAME) {
                toolSearchActivations(tool).forEach { use(it) }
            } else if (tool.toolName.isNotBlank()) {
                use(tool.toolName)
            }
        }
    }
    // The most recently used win when a very long chat activated more than the cap.
    return names.filterNot { it in CORE_TOOL_NAMES }.takeLast(limit).toSet()
}

/** Names a finished `tool_search` call made available (its output lists them as available_now). */
private fun toolSearchActivations(call: UIMessagePart.Tool): List<String> {
    val text = call.output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
    if (text.isBlank()) return emptyList()
    val tools = runCatching { (Json.parseToJsonElement(text) as? JsonObject)?.get("tools") as? JsonArray }
        .onFailure { me.rerere.common.android.Logging.log("ToolExposure", "unreadable tool_search output: ${it.message}") }
        .getOrNull() ?: return emptyList()
    return tools.mapNotNull { entry ->
        val obj = entry as? JsonObject ?: return@mapNotNull null
        val status = (obj["status"] as? JsonPrimitive)?.content
        if (status != null && status != "available_now") return@mapNotNull null
        (obj["name"] as? JsonPrimitive)?.content
    }
}

/** Upper bound on tools one turn can activate, so the schema cannot grow unbounded. */
internal const val MAX_ACTIVATED_TOOLS = 40

/**
 * Always-visible tools when deferred loading is on. Curated for daily operation: meta,
 * memory/continuity, the reading stack, skills, job management, the Telegram bridge, and
 * the screen-control entry points. Everything else (media generation, files, workspaces,
 * ssh/termux, telegram admin, MCP, sensors, keystore, ...) is one `tool_search` away.
 *
 * Membership is pinned by ToolExposureTest; grow deliberately, not accidentally.
 */
internal val CORE_TOOL_NAMES: Set<String> = setOf(
    TOOL_SEARCH_NAME,
    "ask_user",
    "update_plan",
    "get_time_info",
    "memory_tool",
    "memory_search",
    "conversation_search",
    "recent_chats",
    "search_web",
    "web_fetch",
    "web_extract",
    "use_skill",
    "skill_get_content",
    "run_js",
    "schedule_job",
    "list_jobs",
    "trigger_job_now",
    "telegram_send_message",
    "read_window_tree",
    "launch_app",
    "tap",
)

/**
 * Filter the assembled tool list down to what the model may see this step: core names,
 * names activated earlier this turn, and names with calls still pending in the last
 * message. Order is preserved (providers build tool payloads in list order).
 *
 * [pending] is a hard passthrough: hiding a tool whose call the model already made would
 * strand approval/execution paths that resolve the call against this same list.
 */
internal fun exposedTools(
    full: List<Tool>,
    core: Set<String> = CORE_TOOL_NAMES,
    activated: Set<String>,
    pending: Set<String>,
): List<Tool> = full.filter { tool ->
    tool.name in core || tool.name in activated || tool.name in pending
}

/**
 * Deterministic keyword scoring for `tool_search`. Tokenizes the query (words of any script),
 * drops filler words ("turn on the", "can you"), adds the everyday words people use for a tool's
 * name ([TOOL_SEARCH_ALIASES]: flashlight -> torch, text -> sms), weights name hits 3x over
 * description or argument hits, and adds a bonus when the query survives as a contiguous
 * fragment of the name (`set volume` -> `set_volume`). Both sides are folded the same way
 * ([foldForToolSearch]): Azerbaijani or Russian words used to be dropped from the query
 * altogether. Nothing is translated. No embeddings, no network - fast and exactly reproducible
 * in tests.
 */
internal fun scoreToolMatch(rawQuery: String, tool: Tool): Int {
    val query = foldForToolSearch(rawQuery).trim()
    if (query.isEmpty()) return 0
    val words = query.split(TOOL_SEARCH_WORD_BREAK)
        .filter { it.length >= 2 && it !in TOOL_SEARCH_STOP_WORDS }
    val tokens = (words + words.flatMap { TOOL_SEARCH_ALIASES[it].orEmpty() }).distinct()
    if (tokens.isEmpty()) return 0
    val name = foldForToolSearch(tool.name)
    val description = foldForToolSearch(tool.description)
    // Argument names and their descriptions, which Anthropic's tool search reads too.
    val arguments = foldForToolSearch(toolArgumentText(tool))
    var score = 0
    for (token in tokens) {
        if (name.contains(token)) score += 3
        if (description.contains(token) || arguments.contains(token)) score += 1
    }
    val underscored = query.replace(Regex("[^a-z0-9_]+"), "_").trim('_')
    if (underscored.length >= 3 && name.contains(underscored)) score += 4
    return score
}

/** Lower case without accents, every script kept: "Şəkİl" -> "sekil", "Ёлка" -> "елка". */
internal fun foldForToolSearch(text: String): String =
    TOOL_SEARCH_MARKS.replace(java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD), "")
        // Azerbaijani letters that have no accent to strip.
        .replace('ə', 'e')
        .replace('ı', 'i')

private val TOOL_SEARCH_WORD_BREAK = Regex("[^\\p{L}\\p{N}_]+")
private val TOOL_SEARCH_MARKS = Regex("[\\p{Mn}]+")

/** A tool's top-level argument names and their descriptions, for [scoreToolMatch]. */
private fun toolArgumentText(tool: Tool): String {
    val schema = try {
        tool.parameters()
    } catch (e: Exception) {
        me.rerere.common.android.Logging.log("ToolExposure", "unreadable parameters of ${tool.name}: ${e.message}")
        null
    }
    val properties = (schema as? InputSchema.Obj)?.properties ?: return ""
    return properties.entries.joinToString(" ") { (key, value) ->
        val description = ((value as? JsonObject)?.get("description") as? JsonPrimitive)?.content.orEmpty()
        "$key $description"
    }
}

/** Words that match half the catalogue and say nothing about the tool wanted. */
internal val TOOL_SEARCH_STOP_WORDS: Set<String> = setOf(
    "on", "off", "to", "of", "in", "at", "by", "it", "is", "my", "me", "an", "or", "and", "the", "for",
    "with", "from", "can", "you", "please", "how", "what", "this", "that", "some", "any", "do", "be",
)

/** Everyday words -> the words the tools' names and descriptions actually use. */
internal val TOOL_SEARCH_ALIASES: Map<String, List<String>> = mapOf(
    "flashlight" to listOf("torch"),
    "light" to listOf("torch", "brightness"),
    "text" to listOf("sms"),
    "texts" to listOf("sms"),
    "message" to listOf("sms", "telegram"),
    "messages" to listOf("sms", "telegram"),
    "photo" to listOf("camera", "photo"),
    "picture" to listOf("camera", "image"),
    "pic" to listOf("camera", "image"),
    "selfie" to listOf("camera"),
    "website" to listOf("web", "url"),
    "page" to listOf("web", "browser"),
    "link" to listOf("url"),
    "music" to listOf("media"),
    "song" to listOf("media"),
    "remind" to listOf("schedule", "job"),
    "reminder" to listOf("schedule", "job"),
    "alarm" to listOf("schedule", "job"),
    "timer" to listOf("schedule", "job"),
    "terminal" to listOf("termux", "shell"),
    "linux" to listOf("termux", "shell"),
    "command" to listOf("termux", "shell"),
    "server" to listOf("ssh"),
    "remember" to listOf("memory"),
    "note" to listOf("memory"),
    "folder" to listOf("files", "directory"),
    "phone" to listOf("call", "telephony"),
    "call" to listOf("call_log", "telephony"),
    "gps" to listOf("location"),
    "where" to listOf("location"),
    "volume" to listOf("volume", "audio"),
    "sound" to listOf("volume", "audio"),
    "silent" to listOf("ringer", "dnd"),
    "mute" to listOf("ringer", "volume"),
    // Documents: the file he names, in his words, finds the tool that makes it (folded keys).
    "pdf" to listOf("make_document"),
    "docx" to listOf("make_document"),
    "word" to listOf("make_document", "docx"),
    "document" to listOf("make_document"),
    "documents" to listOf("make_document"),
    "sened" to listOf("make_document"),
    "документ" to listOf("make_document"),
    "slides" to listOf("make_slides"),
    "slide" to listOf("make_slides"),
    "presentation" to listOf("make_slides"),
    "presentations" to listOf("make_slides"),
    "powerpoint" to listOf("make_slides", "pptx"),
    "pptx" to listOf("make_slides"),
    "deck" to listOf("make_slides"),
    "teqdimat" to listOf("make_slides"),
    "презентация" to listOf("make_slides"),
    "презентацию" to listOf("make_slides"),
    "презентации" to listOf("make_slides"),
    "excel" to listOf("make_spreadsheet", "xlsx"),
    "spreadsheet" to listOf("make_spreadsheet"),
    "xlsx" to listOf("make_spreadsheet"),
    "workbook" to listOf("make_spreadsheet"),
    "cedvel" to listOf("make_spreadsheet"),
    "таблица" to listOf("make_spreadsheet"),
    "таблицу" to listOf("make_spreadsheet"),
)

/** Rank the full tool list against [query]; deterministic order on ties (name asc). */
internal fun rankToolMatches(query: String, full: List<Tool>, limit: Int = 8): List<Tool> =
    full.asSequence()
        .map { it to scoreToolMatch(query, it) }
        .filter { (_, score) -> score > 0 }
        .sortedWith(compareByDescending<Pair<Tool, Int>> { it.second }.thenBy { it.first.name })
        .take(limit)
        .map { it.first }
        .toList()
