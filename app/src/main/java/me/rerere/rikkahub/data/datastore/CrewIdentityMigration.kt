package me.rerere.rikkahub.data.datastore

import me.rerere.rikkahub.data.ai.tools.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_NAME
import me.rerere.rikkahub.data.model.CrewIds
import me.rerere.rikkahub.data.model.Tag
import me.rerere.rikkahub.data.model.isCrewMember
import me.rerere.rikkahub.subagent.SubAgentOverlay
import me.rerere.rikkahub.subagent.SubAgentProfile
import kotlin.uuid.Uuid

/**
 * Crew (B7): every sub-agent becomes a seat that runs as a crew member, a full assistant in the
 * hidden "Crew members" group.
 *
 * 1. Each assistant's own roster: an unlinked seat gets a member cloned from its lead (the child
 *    used to run AS the lead, so the member starts as a copy of it) and is linked to it.
 * 2. The shared library: each entry becomes a seat on every assistant with Sub-agents on (the
 *    same reach it had), unless that roster has it already, by id or by name. An entry that ends
 *    up on no roster becomes a member of its own, so its persona is kept.
 * 3. The library is emptied; the field stays so old JSON decodes.
 * 4. The reserved tag is added once some assistant carries it.
 *
 * Pure, no I/O, and idempotent: member ids are derived ([CrewIds.member]), a member that exists
 * is never overwritten (he may have edited it), linked seats are left alone and the library is
 * empty after one pass. It runs on every decode and on every restore. A member copies none of its
 * lead's request headers: those reach its requests by reference, and only on the lead's provider
 * ([me.rerere.rikkahub.data.model.requestHeadersOf]): a member never holds his proxy's key, so no
 * model it is moved to can carry that key to another company's servers.
 */
object CrewIdentityMigration {

    /** The key of a member that came from the library and found no lead. */
    const val LIBRARY_KEY = "library"

    /** A member's room role is the seat's routing line, cut like the role field. */
    private const val ROLE_MAX = 120

    fun apply(s: Settings): Settings {
        if (s.init || !needsWork(s)) return s
        val original = s.assistants
        val out = original.toMutableList()
        val clones = mutableListOf<Assistant>()
        val known = original.mapTo(HashSet()) { it.id }

        fun seatOn(lead: Assistant, profile: SubAgentProfile): SubAgentProfile {
            if (profile.linkedAssistantId != null) return profile
            val id = CrewIds.member(lead.id.toString(), profile.id)
            if (known.add(id)) clones += clone(lead, profile, id)
            return profile.copy(linkedAssistantId = id, memory = mapMemory(profile.memory))
        }

        // 1. Per-assistant rosters.
        original.forEachIndexed { index, lead ->
            if (lead.isCrewMember() || lead.subAgents.none { it.linkedAssistantId == null }) return@forEachIndexed
            out[index] = lead.copy(subAgents = lead.subAgents.map { seatOn(lead, it) })
        }

        // 2. The library. Shadowing by name is checked against each roster as it stood before the
        // library came in: two library entries with one name stay a loud error at dispatch, as today.
        val namesBefore = out.map { lead -> lead.subAgents.mapNotNull { nameKey(it.name) }.toSet() }
        for (shared in s.subAgents) {
            var seated = false
            original.indices.forEach { index ->
                val lead = out[index]
                if (lead.isCrewMember() || LocalToolOption.SubAgents !in lead.localTools) return@forEach
                if (lead.subAgents.any { it.id == shared.id }) {
                    seated = true
                    return@forEach
                }
                if (nameKey(shared.name)?.let { it in namesBefore[index] } == true) return@forEach
                out[index] = lead.copy(subAgents = lead.subAgents + seatOn(lead, shared))
                seated = true
            }
            if (!seated && shared.linkedAssistantId == null) {
                val id = CrewIds.member(LIBRARY_KEY, shared.id)
                if (known.add(id)) clones += clone(baseForOrphan(s), shared, id)
            }
        }

        val assistants = out + clones
        val tags = if (assistants.any { it.isCrewMember() } && s.assistantTags.none { it.id == CREW_MEMBERS_TAG_ID }) {
            s.assistantTags + Tag(CREW_MEMBERS_TAG_ID, CREW_MEMBERS_TAG_NAME)
        } else {
            s.assistantTags
        }
        return s.copy(assistants = assistants, subAgents = emptyList(), assistantTags = tags)
    }

    private fun needsWork(s: Settings): Boolean =
        s.subAgents.isNotEmpty() ||
            s.assistants.any { a -> !a.isCrewMember() && a.subAgents.any { it.linkedAssistantId == null } } ||
            (s.assistants.any { it.isCrewMember() } && s.assistantTags.none { it.id == CREW_MEMBERS_TAG_ID })

    /**
     * A member as its seat ran before: the lead's runtime settings (tools, prompts it injects,
     * request parameters) with the seat's persona, model and face, and none of the lead's request
     * headers. Lessons stay on the seat: the dispatch adds them to the prompt, and copying them here
     * too would say them twice.
     */
    internal fun clone(lead: Assistant, profile: SubAgentProfile, id: Uuid): Assistant = lead.copy(
        id = id,
        name = profile.name,
        systemPrompt = profile.systemPrompt,
        // A seat with no model of its own ran on the lead's.
        chatModelId = profile.modelId ?: lead.chatModelId,
        // Only its own headers: the lead's reach its requests at request time, on the lead's provider
        // only (requestHeadersOf), a key rotated on the lead with them.
        customHeaders = emptyList(),
        // No managed file is shared: deleting a member, or changing its face or background, deletes
        // its files, and those were the seat's picture and the lead's background. The picture stays
        // the seat's own face; the member shows the seat's emoji, else its look.
        avatar = avatarOf(profile),
        background = null,
        look = profile.look,
        accent = profile.accent,
        roomRole = profile.description.take(ROLE_MAX),
        roomVoice = "",
        // Not the lead's tags: those would show it in the lead's tag groups.
        tags = listOf(CREW_MEMBERS_TAG_ID),
        enableMemory = false,
        useGlobalMemory = false,
        enableRecentChatsReference = false,
        // One level deep: a member leads no crew of its own.
        subAgents = emptyList(),
        subAgentModelId = null,
        subAgentSystemPrompt = "",
        maxConcurrentSubAgents = Assistant().maxConcurrentSubAgents,
        localTools = lead.localTools.filterNot { it == LocalToolOption.SubAgents },
    )

    /**
     * An unlinked seat's memory as a linked one: "own" without a linked assistant meant no memory,
     * so it becomes "none"; "shared" stays (it still runs as the lead, in the lead's memory).
     */
    internal fun mapMemory(raw: String): String = when (SubAgentOverlay.memoryMode(raw)) {
        SubAgentOverlay.MEMORY_SHARED -> SubAgentOverlay.MEMORY_SHARED
        else -> SubAgentOverlay.MEMORY_NONE
    }

    private fun avatarOf(profile: SubAgentProfile): Avatar =
        profile.avatar?.takeIf { it.isNotBlank() }?.let { Avatar.Emoji(it) } ?: Avatar.Dummy

    /** The assistant a library entry with no lead is cloned from: the shipped default, else the current one. */
    private fun baseForOrphan(s: Settings): Assistant {
        val visible = s.assistants.filterNot { it.isCrewMember() }
        return visible.firstOrNull { it.id == DEFAULT_ASSISTANT_ID }
            ?: visible.firstOrNull { it.id == s.assistantId }
            ?: visible.firstOrNull()
            ?: Assistant()
    }

    /** Today's shadowing rule: names compare trimmed and case-blind; a blank name shadows nothing. */
    private fun nameKey(name: String): String? = name.trim().lowercase().takeIf { it.isNotEmpty() }
}
