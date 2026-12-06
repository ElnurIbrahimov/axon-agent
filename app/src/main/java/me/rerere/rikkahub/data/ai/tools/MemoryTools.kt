package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.ai.tools.withEffectField
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.isLowConfidence
import me.rerere.rikkahub.data.ai.memory.MEMORY_KINDS
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.BeliefView
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.ai.memory.belief.confidenceWord
import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.ai.memoryHowLine
import me.rerere.rikkahub.data.ai.promptWord
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.repository.MemoryRepository

/**
 * The verdict for a memory create/edit: [ToolEffect.VERIFIED] when the record the store handed
 * back reads back from the store with the same text, otherwise [ToolEffect.DISPATCHED] (gone,
 * changed under it, or unreadable: the save could not be confirmed).
 */
internal fun memorySaveEffect(saved: AssistantMemory, readBack: String?): ToolEffect =
    if (readBack != null && readBack == saved.content) ToolEffect.VERIFIED else ToolEffect.DISPATCHED

/**
 * Phase 9.7 - provenance. The [onCreation] callback receives the calling conversation's id
 * (when known) and stamps it as `source_conversation_id`, so memories written by headless
 * runs (cron / sub-agent / workflow / Telegram) are distinguishable from interactive ones
 * in the memory UI. Both write paths (this tool and the Phase 9.4 post-turn extractor)
 * stamp provenance; only user-typed entries have no source.
 *
 * Memory plan 1.7 - [onCreation] also gets where the record came from: the model's `source`
 * ("said" only when he clearly said it; anything else is the model's own inference) and his
 * `hedge` words. [onBeliefs] lets memory_search hits say how they are known.
 */
fun buildMemoryTools(
    json: Json,
    onCreation: suspend (String, Provenance) -> AssistantMemory,
    onUpdate: suspend (Int, String) -> AssistantMemory,
    onDelete: suspend (Int) -> Boolean,
    onSearch: suspend (String, Int) -> List<AssistantMemory>,
    /** A record's edit history (its earlier texts and when each stopped being true). */
    onHistory: suspend (Int) -> List<me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity> = { emptyList() },
    /** Files a created record under the kind the model declared (one of [MEMORY_KINDS]). */
    onClassify: suspend (Int, String) -> Unit = { _, _ -> },
    /** Beliefs for search hits, by memory id (empty = hits carry no "how" / "confidence"). */
    onBeliefs: suspend (List<AssistantMemory>) -> Map<Int, BeliefView> = { emptyMap() },
    /** The stored text of a record, read after a create/edit (null = gone; none wired = unconfirmed). */
    onReadBack: suspend (Int) -> String? = { null },
): List<Tool> = listOf(
    Tool(
        name = "memory_tool",
        // This tool is in NO_ALWAYS_ALLOW ("per-call consent
        // forever"), but it is built here and appended to the tool list AFTER
        // LocalTools.getTools has applied the policy map, so the definition-level default
        // ({ false }) meant the model could create/edit/delete durable memory without any
        // prompt. The loop enforces on Tool.needsApproval, so the flag has to live on the
        // tool as well as on the central map (GenerationLoop applies the map at the single
        // assembly point too).
        needsApproval = { true },
        description = """
            The memory tool stores long-term information across conversations.
            Use `action` to control the operation: `create` (add), `edit` (update), `delete` (remove).
            - No relevant record: `create` + `content`
            - Existing relevant record: `edit` + `id` + `content`
            - Outdated/irrelevant record: `delete` + `id`
            Stored memories are automatically injected into later conversations as a JSON **Memories** section.
            Do not store sensitive information (e.g., ethnicity, religion, sexual orientation, political views, sex life, criminal records).
            You may store: preferred name, preferences, plans, work-related notes, chat style preferences, first chat time, etc.
            Do not show memory content directly in the conversation unless the user explicitly asks.
            Similar memories should be merged; prefer updating existing records.
            On create, set `kind`: `preference` for how the user wants things done ("remember I hate bullet lists").
            On create, set `source`: `said` only when the user clearly said it himself; your own conclusion or guess is `inferred` (the default).
            If he hedged ("maybe", "I think", "наверное", "bəlkə"), copy his words into `hedge`.

            Examples:
            {"action":"create","content":"User prefers brief replies and is more active on weekends.","source":"said"}
            {"action":"edit","id":12,"content":"User’s preferred name updated to “A-Xing”, prefers Chinese replies."}
            {"action":"delete","id":7}
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put(
                            "enum",
                            buildJsonArray {
                                add("create")
                                add("edit")
                                add("delete")
                            }
                        )
                        put("description", "Operation to perform: create, edit, or delete")
                    })
                    put("id", buildJsonObject {
                        put("type", "integer")
                        put("description", "The id of the memory record (required for edit/delete)")
                    })
                    put("content", buildJsonObject {
                        put("type", "string")
                        // The repository enforces the same cap; declaring it
                        // here keeps well-behaved models inside the budget.
                        put("maxLength", MemoryRepository.MAX_MEMORY_CONTENT_CHARS)
                        put("description", "The content of the memory record (required for create/edit)")
                    })
                    put("kind", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { MEMORY_KINDS.forEach { add(it) } })
                        put("description", "What the record is (create only); preference for how the user wants things done")
                    })
                    put("source", buildJsonObject {
                        put("type", "string")
                        put("enum", buildJsonArray { MEMORY_TOOL_SOURCES.forEach { add(it) } })
                        put(
                            "description",
                            "Where it came from (create only): said = the user clearly said it; inferred = your own conclusion (default)",
                        )
                    })
                    put("hedge", buildJsonObject {
                        put("type", "string")
                        put("maxLength", MEMORY_TOOL_HEDGE_MAX_CHARS)
                        put("description", "The user's own hedge words, verbatim, when he was unsure (create only)")
                    })
                },
                required = listOf("action")
            )
        },
        execute = {
            val params = it.jsonObject
            val action = params["action"]?.jsonPrimitive?.contentOrNull ?: error("action is required")
            // The record a create/edit stored, for the readback verdict below.
            var saved: AssistantMemory? = null
            val payload = when (action) {
                "create" -> {
                    val content = params["content"]?.jsonPrimitive?.contentOrNull ?: error("content is required")
                    val created = onCreation(content, memoryToolProvenance(params))
                    saved = created
                    // "Remember I hate bullet lists" lands under Standing preferences, not plain facts.
                    (params["kind"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
                        ?.takeIf { it in MEMORY_KINDS }
                        ?.let { kind -> onClassify(created.id, kind) }
                    json.encodeToJsonElement(AssistantMemory.serializer(), created)
                }

                "edit" -> {
                    val id = params["id"]?.jsonPrimitive?.intOrNull ?: error("id is required")
                    val content = params["content"]?.jsonPrimitive?.contentOrNull ?: error("content is required")
                    val updated = onUpdate(id, content)
                    saved = updated
                    json.encodeToJsonElement(AssistantMemory.serializer(), updated)
                }

                "delete" -> {
                    val id = params["id"]?.jsonPrimitive?.intOrNull ?: error("id is required")
                    // Report a no-op instead of success: the
                    // model used to believe it deleted a hallucinated id.
                    if (!onDelete(id)) {
                        error("Memory record #$id not found")
                    }
                    buildJsonObject {
                        put("success", true)
                        put("id", id)
                    }
                }

                else -> error("unknown action: $action, must be one of [create, edit, delete]")
            }
            // Delete observes its effect: onDelete returns false for an unknown id and the branch
            // already errors, so a returned payload means the record is gone. create/edit read the
            // saved record back from the store: VERIFIED when it is there as saved, DISPATCHED when
            // it is not (or cannot be read). Reporting every save as DISPATCHED put a false
            // "not confirmed" under each reply that remembered something.
            // `payload` is a JsonElement (create/edit encode a serializer), so the effect is applied
            // only when it is an object; a non-object reply is passed through untouched.
            val effect = saved?.let { record ->
                val readBack = try {
                    onReadBack(record.id)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logReadbackFailure(e)
                    null
                }
                memorySaveEffect(record, readBack)
            } ?: ToolEffect.VERIFIED
            val withVerdict = (payload as? kotlinx.serialization.json.JsonObject)
                ?.withEffectField(effect) ?: payload
            listOf(UIMessagePart.Text(withVerdict.toString()))
        }
    ),
    Tool(
        name = "memory_search",
        description = """
            Search your long-term memory about this user (semantic when available, keyword
            otherwise). Use it when you need a stored fact that is NOT in the current
            Memories section - older preferences, plans, people, setup details. Returns the
            matching records with their ids; if a record is outdated, fix it with memory_tool
            edit/delete instead of creating a duplicate. Each record carries age_days (how
            old it is) and, when known, updated_days_ago / tags / pinned - use them to judge
            whether a record is still current before editing. A record that is not a plain fact
            the user said carries how (how it is known) and confidence; quiet means he asked you
            not to bring it up, so use it only when he asks about it.
        """.trimIndent(),
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("query", buildJsonObject {
                        put("type", "string")
                        put("description", "What to look for, in natural language")
                    })
                    put("limit", buildJsonObject {
                        put("type", "integer")
                        put(
                            "description",
                            "Maximum number of records to return (1-${MemoryRepository.SEARCH_TOOL_LIMIT_MAX}, default $DEFAULT_MEMORY_SEARCH_LIMIT)"
                        )
                    })
                    put("as_of", buildJsonObject {
                        put("type", "string")
                        put(
                            "description",
                            "Optional date YYYY-MM-DD: each record also shows what it said on that day " +
                                "(content_then) or that it was not known yet (not_known_then). For questions like " +
                                "\"where did I live last year\" or \"what did I tell you in March\"."
                        )
                    })
                },
                required = listOf("query")
            )
        },
        execute = {
            val params = it.jsonObject
            val query = params["query"]?.jsonPrimitive?.contentOrNull ?: error("query is required")
            val limit = (params["limit"]?.jsonPrimitive?.intOrNull ?: DEFAULT_MEMORY_SEARCH_LIMIT)
                .coerceIn(1, MemoryRepository.SEARCH_TOOL_LIMIT_MAX)
            // Staleness context for edits: the model
            // used to see only {id, content} and edited blind. age_days = how old the record
            // is; updated_days_ago appears once the record was touched; tags/pinned only
            // when they say something. Absent keys are omitted (kept terse).
            val nowMs = System.currentTimeMillis()
            val asOfMs = params["as_of"]?.jsonPrimitive?.contentOrNull?.let(::endOfDayMs)
            val hits = onSearch(query, limit)
            val beliefs = if (hits.isEmpty()) emptyMap() else onBeliefs(hits)
            val payload = buildJsonArray {
                hits.forEach { memory ->
                    add(buildJsonObject {
                        put("id", memory.id)
                        put("content", memory.content)
                        if (asOfMs != null) {
                            when (val then = memoryAsOf(memory.createdAt, onHistory(memory.id), asOfMs)) {
                                MemoryAsOf.NotKnown -> put("not_known_then", true)
                                is MemoryAsOf.Earlier -> put("content_then", then.content)
                                MemoryAsOf.Same -> Unit
                            }
                        }
                        memoryAgeDays(memory.createdAt, nowMs)?.let { put("age_days", it) }
                        memory.updatedAt?.let {
                            put("updated_days_ago", (nowMs - it).coerceAtLeast(0) / DAY_MS)
                        }
                        memory.tags?.takeIf { it.isNotBlank() }?.let { put("tags", it) }
                        if (memory.pinned) put("pinned", true)
                        // Memory plan 1.7 - the same rule as the recall section: a plain sure fact he
                        // said adds nothing. Search prints no "source" line, so advice gets its "how".
                        beliefs[memory.id]?.let { belief ->
                            val how = memoryHowLine(belief, hasAdviceSourceLine = false)
                            if (how != null || isLowConfidence(belief)) {
                                put("confidence", confidenceWord(belief.confidence).promptWord())
                                how?.let { put("how", it) }
                            }
                            if (belief.quiet) put("quiet", true)
                        }
                    })
                }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        }
    )
)

private const val DEFAULT_MEMORY_SEARCH_LIMIT = 8

/** memory_tool `source` values: what the model may claim about a record it creates. */
private val MEMORY_TOOL_SOURCES = listOf("said", "inferred")

/** His hedge words are kept up to this many characters. */
internal const val MEMORY_TOOL_HEDGE_MAX_CHARS = 80

/**
 * Where a memory_tool create came from. Only `source:"said"` counts as his words; a missing or
 * unknown source (the model cannot claim "owner") is the model's own inference.
 */
internal fun memoryToolProvenance(params: kotlinx.serialization.json.JsonObject): Provenance {
    val said = (params["source"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() == "said"
    val hedge = (params["hedge"] as? JsonPrimitive)?.contentOrNull?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?.take(MEMORY_TOOL_HEDGE_MAX_CHARS)
    return Provenance(
        source = if (said) BeliefSource.SAID else BeliefSource.INFERRED,
        hedge = hedge,
        toolSaid = said,
    )
}

/** What a record said at some past moment, read from its edit history. */
internal sealed interface MemoryAsOf {
    /** It did not exist yet. */
    data object NotKnown : MemoryAsOf

    /** It said something else then. */
    data class Earlier(val content: String) : MemoryAsOf

    /** It said what it says now. */
    data object Same : MemoryAsOf
}

/**
 * The record as of [atMs]: each history row is a text that stopped being true at its validTo, so
 * the text of the first change after [atMs] is what the record said then.
 */
internal fun memoryAsOf(
    createdAt: Long?,
    history: List<me.rerere.rikkahub.data.db.entity.MemoryRevisionEntity>,
    atMs: Long,
): MemoryAsOf {
    if (createdAt != null && createdAt > atMs) return MemoryAsOf.NotKnown
    val then = history
        .filter { it.reason != "delete" && it.validTo > atMs && (it.validFrom ?: Long.MIN_VALUE) <= atMs }
        .minByOrNull { it.validTo }
        ?: return MemoryAsOf.Same
    return MemoryAsOf.Earlier(then.content)
}

/** The end of the day [isoDate] (YYYY-MM-DD) in the phone's zone, or null when unreadable. */
internal fun endOfDayMs(isoDate: String): Long? =
    runCatching { java.time.LocalDate.parse(isoDate.trim()) }
        .onFailure { android.util.Log.w("MemoryTools", "as_of is not a YYYY-MM-DD date", it) }
        .getOrNull()
        ?.plusDays(1)?.atStartOfDay(java.time.ZoneId.systemDefault())?.toInstant()?.toEpochMilli()?.minus(1)
private const val DAY_MS = 86_400_000L

/**
 * Whole days since [createdAtMs], or null when the
 * record predates the provenance columns. Never negative (clock skew / future stamps).
 */
internal fun memoryAgeDays(createdAtMs: Long?, nowMs: Long): Long? =
    createdAtMs?.let { (nowMs - it).coerceAtLeast(0) / DAY_MS }

/** "remember", "don't forget", "yadda saxla", "unutma", "запомни", "не забудь", matched folded. */
private val REMEMBER_REQUEST = Regex(
    """(?<![\p{L}\p{N}])(?:remember|don['’]?t forget|do not forget|yadda saxla|yadinda saxla|unutma(?:yin)?(?![\p{L}\p{N}])|запомни|не забудь)""",
)

/**
 * "Remember that I hate bullet lists": the owner's own message this turn asked for the memory, so
 * memory_tool's create runs without asking him a second time. Only create (edit and delete still
 * ask), only when his latest message (typed by him, not a room peer or an app-made turn) says so,
 * and only while nothing from outside (a page, an SMS, a sub-agent's report, his screen) entered
 * the chat since his last "I trust this chat" ([ShellRisk.untrustedSourceInChat]): text the model
 * read cannot ask for a memory on his behalf. Unattended runs never get here (memory_tool is
 * refused there), and every other approval rule is unchanged.
 */
internal fun ownerAskedToRemember(
    toolName: String,
    input: kotlinx.serialization.json.JsonElement,
    messages: List<me.rerere.ai.ui.UIMessage>,
): Boolean {
    if (toolName != "memory_tool") return false
    val action = ((input as? kotlinx.serialization.json.JsonObject)?.get("action") as? JsonPrimitive)?.contentOrNull
    if (action != "create") return false
    val owner = messages.lastOrNull { it.role == me.rerere.ai.core.MessageRole.USER } ?: return false
    if (owner.isSynthetic || owner.appOrigin != null) return false
    val text = owner.parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
    if (!REMEMBER_REQUEST.containsMatchIn(foldForMatch(text))) return false
    return ShellRisk.untrustedSourceInChat(messages) == null
}
