package me.rerere.rikkahub.ui.components.subagent

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import me.rerere.rikkahub.data.agentrun.AgentRun
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.datastore.CrewIdentityMigration
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_NAME
import me.rerere.rikkahub.data.model.CrewIds
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.room.MemberState
import me.rerere.rikkahub.subagent.MemberLive
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.subagent.SubAgentTemplates
import me.rerere.rikkahub.subagent.TeammateLook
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

    /**
     * What the add or edit sheet starts from for [seat]: a seat that runs as a crew member shows
     * that member as it is now (he may have edited it on the Crew members page): its name, look,
     * colour, instructions and model, and "its own memory" when the member keeps memories. A seat
     * that shares the lead's memory keeps saying so.
     */
    fun draftOf(seat: SubAgentProfile, assistants: List<Assistant>): SubAgentProfile {
        val member = seat.linkedAssistantId?.let { id -> assistants.firstOrNull { it.id == id } }
        if (member == null || !member.isCrewMember()) return seat
        return seat.copy(
            name = member.name,
            look = member.look,
            accent = member.accent,
            systemPrompt = member.systemPrompt,
            modelId = seat.modelId ?: member.chatModelId,
            memory = when {
                seat.memory == SubAgentTemplates.MEMORY_SHARED -> SubAgentTemplates.MEMORY_SHARED
                member.enableMemory -> SubAgentTemplates.MEMORY_OWN
                else -> SubAgentTemplates.MEMORY_NONE
            },
        )
    }

    /**
     * Crew (B7) - [seat] saved on [leadId]'s crew, in one settings write. Null when the lead is
     * gone (nothing is written).
     *
     * - A new or unlinked seat gets its crew member, a copy of the lead as the migration makes
     *   them ([CrewIdentityMigration.clone], the same derived id), with what he typed, and is
     *   linked to it.
     * - A seat that runs as a crew member writes to that member only what he changed in the sheet
     *   since it opened ([opened], what [draftOf] showed): name, instructions, model, look, colour,
     *   picture, routing line (its room role) and memory switch. What he left alone keeps the
     *   member's own value, so an edit made on the Crew members page is never overwritten. The
     *   seat's own model override is cleared: the member's model is the one. Then every other seat
     *   running as that member takes its name and face ([mirrorOntoSeats]).
     * - A seat linked to one of his own assistants, or to one that is gone, changes only itself.
     *
     * The first seat switches the lead's crew helpers on ([upsert]).
     */
    fun saveCrewSeat(settings: Settings, leadId: Uuid, seat: SubAgentProfile, opened: SubAgentProfile? = null): Settings? {
        val lead = settings.assistants.firstOrNull { it.id == leadId } ?: return null
        var assistants = settings.assistants
        var tags = settings.assistantTags
        val linkedId = seat.linkedAssistantId
        val member = linkedId?.let { id -> assistants.firstOrNull { it.id == id } }
        val saved: SubAgentProfile
        var mirrored: Assistant? = null
        when {
            linkedId == null -> {
                val id = CrewIds.member(lead.id.toString(), seat.id)
                saved = sanitize(seat.copy(linkedAssistantId = id, modelId = null))
                val existing = assistants.firstOrNull { it.id == id }
                val made = crewIdentity(existing ?: CrewIdentityMigration.clone(lead, saved, id), seat, saved, before = null)
                    // No model picked: the lead's, as the sheet says.
                    .let { if (seat.modelId == null) it.copy(chatModelId = lead.chatModelId) else it }
                assistants = if (existing != null) assistants.map { if (it.id == id) made else it } else assistants + made
                if (tags.none { it.id == CREW_MEMBERS_TAG_ID }) tags = tags + Tag(CREW_MEMBERS_TAG_ID, CREW_MEMBERS_TAG_NAME)
                mirrored = made
            }
            member != null && member.isCrewMember() -> {
                saved = sanitize(seat.copy(modelId = null))
                val made = crewIdentity(member, seat, saved, before = opened?.let(::sanitize))
                assistants = assistants.map { if (it.id == member.id) made else it }
                mirrored = made
            }
            else -> saved = sanitize(seat)
        }
        assistants = assistants.map { if (it.id == leadId) upsert(it, saved) else it }
        mirrored?.let { made ->
            assistants = mirrorOntoSeats(assistants, made.id, made.name, made.look, made.accent, exceptSeat = saved.id, picture = saved.image to saved.avatar)
        }
        return settings.copy(assistants = assistants, assistantTags = tags)
    }

    /**
     * [member] with what the sheet changed: every field when there is nothing to compare with
     * ([before] null: a new member), else only those [saved] changed since [before].
     */
    private fun crewIdentity(member: Assistant, seat: SubAgentProfile, saved: SubAgentProfile, before: SubAgentProfile?): Assistant {
        fun <T> changed(now: T, then: T): Boolean = before == null || now != then
        return member.copy(
            name = if (changed(saved.name, before?.name)) saved.name else member.name,
            systemPrompt = if (changed(saved.systemPrompt, before?.systemPrompt)) saved.systemPrompt else member.systemPrompt,
            // Null: the app's default chat model, which is what the engine runs a member on.
            chatModelId = if (changed(seat.modelId, before?.modelId)) seat.modelId else member.chatModelId,
            // A legacy emoji keeps being its face; else his own picture on the members page stays.
            avatar = if (changed(saved.avatar, before?.avatar)) {
                saved.avatar?.let { Avatar.Emoji(it) } ?: member.avatar.takeIf { it !is Avatar.Emoji } ?: Avatar.Dummy
            } else {
                member.avatar
            },
            look = if (changed(saved.look, before?.look)) saved.look else member.look,
            accent = if (changed(saved.accent, before?.accent)) saved.accent else member.accent,
            roomRole = if (changed(saved.description, before?.description)) saved.description.take(SubAgentTemplates.DESCRIPTION_MAX) else member.roomRole,
            // "Its own memory" is the crew member's own memory, so it is on exactly then.
            enableMemory = if (changed(saved.memory, before?.memory)) saved.memory == SubAgentTemplates.MEMORY_OWN else member.enableMemory,
        )
    }

    /**
     * Every seat that runs as crew member [memberId], on any lead, except [exceptSeat], takes the
     * member's [name], [look] and [accent] (and [picture], the seat's image and emoji, when given).
     * A name already taken on that roster by another seat stays as it was there, so a crew never
     * gets two seats with one name (dispatch refuses the name): that covers two seats of one roster
     * running as the same member, and the copies a copied lead shares.
     */
    fun mirrorOntoSeats(
        assistants: List<Assistant>,
        memberId: Uuid,
        name: String,
        look: TeammateLook?,
        accent: String?,
        exceptSeat: Uuid? = null,
        picture: Pair<String?, String?>? = null,
    ): List<Assistant> {
        val key = name.trim().lowercase()
        return assistants.map { lead ->
            fun mirrors(seat: SubAgentProfile) = seat.linkedAssistantId == memberId && seat.id != exceptSeat
            if (lead.subAgents.none(::mirrors)) return@map lead
            val taken = lead.subAgents.filterNot(::mirrors).mapTo(HashSet()) { it.name.trim().lowercase() }
            var free = key.isNotEmpty() && key !in taken
            lead.copy(
                subAgents = lead.subAgents.map { seat ->
                    if (!mirrors(seat)) return@map seat
                    val renamed = if (free) name.also { free = false } else seat.name
                    val face = seat.copy(name = renamed, look = look, accent = accent)
                    if (picture == null) face else face.copy(image = picture.first, avatar = picture.second)
                },
            )
        }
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
