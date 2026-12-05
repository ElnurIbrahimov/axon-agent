package me.rerere.rikkahub.ui.components.subagent

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentTemplates
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

/** A run of one teammate as its desk lists it, read back from the run ledger. */
data class SubAgentPastRun(
    val runId: String,
    val label: String,
    /** The ledger status name (`succeeded`, `failed`, `cancelled`, `timed_out`, `process_lost`, `running`...). */
    val status: String,
    val startedAtMs: Long,
    val finishedAtMs: Long?,
    val tokens: Long?,
    val childConversationId: String?,
    val error: String?,
)

/** A teammate taken off the roster, kept for Undo. */
data class RemovedSubAgent(val profile: SubAgentProfile, val index: Int)

/**
 * Batch 4 Team - the roster rules the drawer and its sheets share, kept pure so they are
 * tested without Compose: names, saving into an assistant, Teach, the folded rows, and the
 * "Ask directly" draft.
 */
object SubAgentRosterOps {

    const val NAME_MAX = 40
    const val LESSONS_MAX = 10
    const val LESSON_MAX_CHARS = 200

    /** Rows shown before "Show all". */
    const val FOLDED_ROWS = 4

    enum class NameProblem { EMPTY, AT_SIGN, TAKEN }

    /**
     * [problem] blocks saving; [clashesWith] is only a warning: an assistant (or room member) with
     * the same name, which an @mention could reach instead.
     */
    data class NameCheck(val problem: NameProblem?, val clashesWith: String?) {
        val ok: Boolean get() = problem == null
    }

    /**
     * Checks [name] for the teammate [selfId]: not blank, no `@` (the mention adds it), unique on
     * this roster (any case), and warns when one of [assistantNames] is the same.
     */
    fun checkName(
        name: String,
        selfId: Uuid,
        roster: List<SubAgentProfile>,
        assistantNames: Collection<String>,
    ): NameCheck {
        val trimmed = name.trim()
        val problem = when {
            trimmed.isEmpty() -> NameProblem.EMPTY
            '@' in trimmed -> NameProblem.AT_SIGN
            roster.any { it.id != selfId && it.name.trim().equals(trimmed, ignoreCase = true) } -> NameProblem.TAKEN
            else -> null
        }
        val clash = if (trimmed.isEmpty()) null else assistantNames.firstOrNull { it.trim().equals(trimmed, ignoreCase = true) }
        return NameCheck(problem, clash?.trim())
    }

    /**
     * The picture a new start point gets on the add sheet: its own (an assistant's photo, a shared
     * teammate's image), else the one he uploaded there; never one an earlier start point brought.
     */
    fun startImage(own: String?, uploaded: String?): String? = own ?: uploaded

    /** What gets saved: trimmed text, the routing line capped, and "own" memory only when linked. */
    fun sanitize(profile: SubAgentProfile): SubAgentProfile = profile.copy(
        name = profile.name.trim().take(NAME_MAX),
        description = profile.description.trim().take(SubAgentTemplates.DESCRIPTION_MAX),
        systemPrompt = profile.systemPrompt.trim(),
        avatar = profile.avatar?.trim()?.takeIf { it.isNotEmpty() },
        image = profile.image?.trim()?.takeIf { it.isNotEmpty() },
        look = profile.look?.let { it.copy(variant = it.variant.coerceIn(0, 999)) },
        memory = when (profile.memory) {
            SubAgentTemplates.MEMORY_SHARED -> SubAgentTemplates.MEMORY_SHARED
            SubAgentTemplates.MEMORY_OWN ->
                if (profile.linkedAssistantId != null) SubAgentTemplates.MEMORY_OWN else SubAgentTemplates.MEMORY_NONE
            else -> SubAgentTemplates.MEMORY_NONE
        },
        lessons = profile.lessons.takeLast(LESSONS_MAX),
    )

    /**
     * [assistant] with [profile] saved: replaced in place when it is on the roster, else added at
     * the end. The first teammate switches the assistant's sub-agents tool on; later ones leave
     * that switch as he set it.
     */
    fun upsert(assistant: Assistant, profile: SubAgentProfile): Assistant {
        val roster = assistant.subAgents
        val index = roster.indexOfFirst { it.id == profile.id }
        val next = if (index >= 0) roster.toMutableList().apply { set(index, profile) } else roster + profile
        val firstOne = roster.isEmpty() && index < 0
        val tools = if (firstOne && LocalToolOption.SubAgents !in assistant.localTools) {
            assistant.localTools + LocalToolOption.SubAgents
        } else {
            assistant.localTools
        }
        return assistant.copy(subAgents = next, localTools = tools)
    }

    /** [assistant] without teammate [id], and what was removed (null when it was not there). */
    fun remove(assistant: Assistant, id: Uuid): Pair<Assistant, RemovedSubAgent?> {
        val index = assistant.subAgents.indexOfFirst { it.id == id }
        if (index < 0) return assistant to null
        val removed = RemovedSubAgent(assistant.subAgents[index], index)
        return assistant.copy(subAgents = assistant.subAgents.filterIndexed { i, _ -> i != index }) to removed
    }

    /** Undo: [removed] back where it was (never twice). */
    fun restore(assistant: Assistant, removed: RemovedSubAgent): Assistant {
        if (assistant.subAgents.any { it.id == removed.profile.id }) return assistant
        val next = assistant.subAgents.toMutableList()
        next.add(removed.index.coerceIn(0, next.size), removed.profile)
        return assistant.copy(subAgents = next)
    }

    /** [assistant] with teammate [id] changed by [change]; unchanged when it is not there. */
    fun edit(assistant: Assistant, id: Uuid, change: (SubAgentProfile) -> SubAgentProfile): Assistant {
        if (assistant.subAgents.none { it.id == id }) return assistant
        return assistant.copy(subAgents = assistant.subAgents.map { if (it.id == id) change(it) else it })
    }

    /**
     * Teach: [lesson] on one line, added last. The same lesson again moves to the end instead of
     * repeating; past [LESSONS_MAX] the oldest goes. A blank lesson changes nothing.
     */
    fun teach(lessons: List<String>, lesson: String): List<String> {
        val line = lesson.replace(Regex("\\s+"), " ").trim().take(LESSON_MAX_CHARS)
        if (line.isEmpty()) return lessons
        val kept = lessons.filterNot { it.equals(line, ignoreCase = true) }
        return (kept + line).takeLast(LESSONS_MAX)
    }

    /** [lessons] without the one at [index]. */
    fun forget(lessons: List<String>, index: Int): List<String> =
        if (index !in lessons.indices) lessons else lessons.filterIndexed { i, _ -> i != index }

    /**
     * The rows the drawer shows, in his roster order (status never reorders them): all when
     * [expanded] or few; otherwise the first [FOLDED_ROWS], plus any later teammate that is
     * working right now (one in [working]), so a running one is never folded away.
     */
    fun visibleRows(roster: List<SubAgentProfile>, expanded: Boolean, working: Set<Uuid>): List<SubAgentProfile> {
        if (expanded || roster.size <= FOLDED_ROWS) return roster
        return roster.filterIndexed { index, profile -> index < FOLDED_ROWS || profile.id in working }
    }

    /** Whether [member] is still going (not ended, not in a final state). */
    fun isLive(member: MemberLive): Boolean =
        member.endedAtMs == null && member.state !in FINAL_STATES

    /** Teammate [agentId]'s runs going now, newest first. */
    fun liveRunsOf(members: Map<String, MemberLive>, agentId: Uuid): List<MemberLive> {
        val key = agentId.toString()
        return members.values.filter { it.agentId == key && isLive(it) }.sortedByDescending { it.startedAtMs }
    }

    /** The teammates with a run going now. */
    fun workingIds(members: Map<String, MemberLive>, roster: List<SubAgentProfile>): Set<Uuid> {
        val live = members.values.filter(::isLive).mapNotNull { it.agentId }.toSet()
        return roster.filter { it.id.toString() in live }.map { it.id }.toSet()
    }

    /** The composer draft after "Ask directly": `@Name ` in front, once. */
    fun askDirectlyDraft(existing: String, name: String): String {
        val mention = "@${name.trim()} "
        val rest = existing.trimStart()
        return if (rest.startsWith(mention, ignoreCase = true)) rest else mention + rest
    }

    /** A token count the short way: 950, 1.2k, 12k, 1.5M. */
    fun compactTokens(count: Long): String = when {
        count < 1_000 -> count.coerceAtLeast(0).toString()
        count < 10_000 -> tenths(count, 100) + "k"
        count < 1_000_000 -> ((count + 500) / 1_000).toString() + "k"
        else -> tenths(count, 100_000) + "M"
    }

    /** [count] / ([unit] × 10), rounded to one decimal, with ".0" left off. */
    private fun tenths(count: Long, unit: Long): String {
        val t = (count + unit / 2) / unit
        return if (t % 10 == 0L) (t / 10).toString() else "${t / 10}.${t % 10}"
    }

    /**
     * The ledger rows that are teammate [agentId]'s runs (matched on the `agent_id` the engine
     * stamps into a run's metadata), newest first.
     */
    fun pastRunsOf(rows: List<AgentRun>, agentId: Uuid): List<SubAgentPastRun> {
        val key = agentId.toString()
        return rows.asSequence()
            .filter { it.kind == AgentRunKind.SubAgent.wire }
            .mapNotNull { row ->
                val meta = metadataOf(row.metadataJson) ?: return@mapNotNull null
                if (meta.text("agent_id") != key) return@mapNotNull null
                val tokensIn = meta.long("tokens_in")
                val tokensOut = meta.long("tokens_out")
                SubAgentPastRun(
                    runId = row.domainId,
                    label = meta.text("label").orEmpty(),
                    status = row.status,
                    startedAtMs = row.startedAtMs ?: row.createdAtMs,
                    finishedAtMs = row.finishedAtMs,
                    tokens = if (tokensIn == null && tokensOut == null) null else (tokensIn ?: 0L) + (tokensOut ?: 0L),
                    childConversationId = meta.text("child_conversation_id"),
                    error = row.lastError,
                )
            }
            .sortedByDescending { it.startedAtMs }
            .toList()
    }

    private val FINAL_STATES = setOf(MemberState.DONE, MemberState.FAILED, MemberState.STOPPED, MemberState.PASSED)

    /** A run's metadata object; null when there is none or it is not a JSON object (an old or cut row). */
    private fun metadataOf(json: String?): JsonObject? {
        if (json.isNullOrBlank()) return null
        return try {
            JsonInstant.parseToJsonElement(json) as? JsonObject
        } catch (malformed: SerializationException) {
            null
        } catch (malformed: IllegalArgumentException) {
            null
        }
    }

    private fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull
}
