package me.rerere.rikkahub.data.ai.memory.ideas

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.data.ai.memory.EXTRACTION_MAX_CHARS
import me.rerere.rikkahub.data.ai.memory.EXTRACTION_MIN_CHARS
import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.ai.memory.isStorableMemoryContent
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.workflow.execution.asText
import me.rerere.rikkahub.workflow.execution.modelOutput

/** Memory plan 3.4 - where an idea stands. Stored as memory_idea.status. */
object IdeaStatus {
    const val ACTIVE = "active"
    const val PARKED = "parked"
    const val ABANDONED = "abandoned"
    const val REALIZED = "realized"

    val ALL = setOf(ACTIVE, PARKED, ABANDONED, REALIZED)

    /** [raw] as a known status, or null. */
    fun of(raw: String?): String? = raw?.trim()?.lowercase()?.takeIf { it in ALL }
}

/** Where an idea was first heard: memory_idea.origin_type; origin_ref is the chat id or the page's day. */
object IdeaOrigins {
    const val CHAT = "chat"
    const val ROOM = "room"
    const val JOURNAL = "journal"
}

/** What the extractor said about an idea: `"idea":{"status":..., "why":..., "revive_if":...}`. */
data class IdeaMeta(
    /** One of [IdeaStatus]; null when the extractor did not say (a new idea is then active). */
    val status: String? = null,
    /** Why it has that status ("parked because ..."). */
    val why: String? = null,
    /** What would make it viable again. */
    val reviveIf: String? = null,
)

/** One idea for the Ideas page and the Today card: the memory's text plus the idea's life. */
data class IdeaView(
    val memoryId: Int,
    val text: String,
    val status: String,
    val statusReason: String?,
    val reviveIf: String?,
    val originType: String,
    val originRef: String?,
    /** The older idea this one re-invents (linked, never merged); null for an original. */
    val parentMemoryId: Int?,
    val createdAt: Long,
    val revivalHits: List<RevivalHit>,
    /** The research question watched for it ("Watch for this"); null when not watched. */
    val watchQuestion: String? = null,
)

/** A research run that may remove what blocked a parked idea: the judge's yes or partly and its line. */
@Serializable
data class RevivalHit(
    val runId: String,
    /** "yes" or "partly". */
    val verdict: String,
    val line: String,
    val atMs: Long,
)

/** The Today card: a parked idea a research run may have revived. */
data class IdeaRevivalCard(
    val memoryId: Int,
    val ideaText: String,
    val line: String,
    val runId: String,
)

/** The chat an idea came from: its title and whether it is a room. */
data class IdeaChat(val title: String, val isRoom: Boolean)

/**
 * "You proposed this on 3 Oct in "Lighthouse"; parked because Y." - what the Noted receipt adds when
 * a new idea re-invents an older one. [chatTitle] is null when it was not a chat (or the chat is
 * gone); [parkedBecause] is null unless the older idea is parked with a reason.
 */
data class ReinventionNote(
    val proposedAtMs: Long,
    val chatTitle: String?,
    val parkedBecause: String?,
)

/** An idea the nightly journal page found in the day's chats. */
data class PageIdea(val statement: String, val status: String)

/** Longest "why" or "revive if" kept: a sentence, never a paragraph. */
internal const val IDEA_NOTE_MAX_CHARS = 240

/** Hits kept per idea; the oldest go first. */
internal const val MAX_REVIVAL_HITS = 20

/** Ideas a journal page may add. */
internal const val MAX_PAGE_IDEAS = 3

private fun note(value: JsonElement?): String? =
    (value as? JsonPrimitive)?.contentOrNull?.trim()?.replace(Regex("\\s+"), " ")
        ?.takeIf { it.isNotEmpty() }?.take(IDEA_NOTE_MAX_CHARS)

/** The extractor's `"idea"` object; null when absent or empty. A status it does not know is dropped. */
internal fun ideaMetaOf(obj: JsonObject): IdeaMeta? {
    val idea = obj["idea"] as? JsonObject ?: return null
    val meta = IdeaMeta(
        status = IdeaStatus.of((idea["status"] as? JsonPrimitive)?.contentOrNull),
        why = note(idea["why"]),
        reviveIf = note(idea["revive_if"]),
    )
    return meta.takeIf { it.status != null || it.why != null || it.reviveIf != null }
}

/** The revival hits stored in [json] (empty when none or unreadable). */
internal fun revivalHitsOf(json: String?): List<RevivalHit> {
    if (json.isNullOrBlank()) return emptyList()
    return try {
        JsonInstant.decodeFromString(ListSerializer(RevivalHit.serializer()), json)
    } catch (e: IllegalArgumentException) {
        android.util.Log.w("IdeaMemory", "unreadable revival hits", e)
        emptyList()
    }
}

internal fun encodeRevivalHits(hits: List<RevivalHit>): String =
    JsonInstant.encodeToString(ListSerializer(RevivalHit.serializer()), hits.takeLast(MAX_REVIVAL_HITS))

/**
 * The ideas of a nightly page answer (`"ideas":[{"statement":...,"status":...}]`): his own ideas
 * stated that day, each a storable memory sentence, at most [MAX_PAGE_IDEAS]. A plain string item
 * is read as an active idea.
 */
fun parsePageIdeas(answer: String): List<PageIdea> {
    val items = modelOutput(answer)["ideas"] as? JsonArray ?: return emptyList()
    return items.mapNotNull { item ->
        val obj = item as? JsonObject
        val text = if (obj != null) obj["statement"] as? JsonPrimitive else item as? JsonPrimitive
        val statement = asText(text).trim().replace(Regex("\\s+"), " ")
        if (statement.length !in EXTRACTION_MIN_CHARS..EXTRACTION_MAX_CHARS || !isStorableMemoryContent(statement)) {
            return@mapNotNull null
        }
        val status = IdeaStatus.of((obj?.get("status") as? JsonPrimitive)?.contentOrNull)
            ?.takeIf { it != IdeaStatus.REALIZED }
            ?: IdeaStatus.ACTIVE
        PageIdea(statement, status)
    }.distinctBy { foldForMatch(it.statement) }.take(MAX_PAGE_IDEAS)
}
