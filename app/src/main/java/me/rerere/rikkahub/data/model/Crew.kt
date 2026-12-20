package me.rerere.rikkahub.data.model

import me.rerere.ai.provider.CustomHeader
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import kotlin.uuid.Uuid

/*
 * Crew: a lead assistant plus its seats (`lead.subAgents`). Every seat runs as a crew member, a
 * full assistant kept in the reserved "Crew members" group. The pickers that start or move a chat
 * leave the members out; the assistants page shows them only under their own tag.
 */

/** The reserved tag of the hidden group. Fixed for good: stored settings and backups carry it. */
val CREW_MEMBERS_TAG_ID: Uuid = Uuid.parse("c7e3a9d2-5b14-4f60-9e8a-2d71b0c4f9e5")

const val CREW_MEMBERS_TAG_NAME = "Crew members"

fun Assistant.isCrewMember(): Boolean = CREW_MEMBERS_TAG_ID in tags

/** The assistants a chat can be started with, shared to or switched to: everyone but the crew members. */
fun Settings.pickableAssistants(): List<Assistant> = assistants.filterNot { it.isCrewMember() }

/** The tag chips of those pickers: the crew members' own tag would pick nobody there. */
fun Settings.pickableTags(): List<Tag> = assistantTags.filterNot { it.id == CREW_MEMBERS_TAG_ID }

/**
 * The assistants page: crew members only while their tag chip is picked; then the picked tags
 * and the name search, as before.
 */
fun assistantPageList(assistants: List<Assistant>, selectedTagIds: Set<Uuid>, query: String): List<Assistant> {
    val showsCrew = CREW_MEMBERS_TAG_ID in selectedTagIds
    return assistants.filter { assistant ->
        (showsCrew || !assistant.isCrewMember()) &&
            (query.isBlank() || assistant.name.contains(query, ignoreCase = true)) &&
            (selectedTagIds.isEmpty() || assistant.tags.any { it in selectedTagIds })
    }
}

/**
 * The tag list after he edited one assistant's tags ([edited] is the whole list the editor holds):
 * the crew members' tag can be neither renamed nor dropped there while it exists in [stored].
 */
fun keepingCrewTag(edited: List<Tag>, stored: List<Tag>): List<Tag> {
    val crew = stored.firstOrNull { it.id == CREW_MEMBERS_TAG_ID } ?: return edited
    return if (edited.any { it.id == CREW_MEMBERS_TAG_ID }) {
        edited.map { if (it.id == CREW_MEMBERS_TAG_ID) crew else it }
    } else {
        edited + crew
    }
}

/**
 * An assistant's own tag ids after he edited them ([edited]): a crew member keeps the crew members'
 * tag and nobody else gets it (B7 fix round). The tag is the hidden group; he leaves or joins it by
 * deleting a member or adding a seat, never from the tag picker.
 */
fun keepingCrewMembership(edited: List<Uuid>, isMember: Boolean): List<Uuid> {
    val others = edited.filter { it != CREW_MEMBERS_TAG_ID }
    return if (isMember) others + CREW_MEMBERS_TAG_ID else others
}

/**
 * Tag clean-up after an edit: tag ids that no tag has leave the assistants, and tags no assistant
 * has leave the list. The crew members' tag is never stripped from an assistant and stays listed
 * (under its reserved name if it went missing) while any assistant carries it: stripped from
 * them, every crew member would show everywhere for good.
 */
fun Settings.withoutUnusedTags(): Settings {
    val valid = assistantTags.mapTo(HashSet()) { it.id } + CREW_MEMBERS_TAG_ID
    val cleaned = assistants.map { assistant ->
        val kept = assistant.tags.filter { it in valid }
        if (kept.size != assistant.tags.size) assistant.copy(tags = kept) else assistant
    }
    val used = cleaned.flatMapTo(HashSet()) { it.tags }
    val listed = assistantTags.filter { it.id in used }
    val tags = if (CREW_MEMBERS_TAG_ID in used && listed.none { it.id == CREW_MEMBERS_TAG_ID }) {
        listed + Tag(CREW_MEMBERS_TAG_ID, CREW_MEMBERS_TAG_NAME)
    } else {
        listed
    }
    if (cleaned == assistants && tags == assistantTags) return this
    return copy(assistants = cleaned, assistantTags = tags)
}

/**
 * The assistants list after a drag on the assistants page: [visible] is the order he sees now,
 * and the assistants it does not show (the crew members) keep their places after it.
 */
fun reorderedAssistants(all: List<Assistant>, visible: List<Assistant>): List<Assistant> {
    val shown = visible.mapTo(HashSet()) { it.id }
    return visible + all.filter { it.id !in shown }
}

object CrewIds {
    /**
     * A crew member's id, derived from its lead's id ([key]; "library" for a member no lead had)
     * and its seat's id. Derived, not random: the migration runs on every decode and every
     * restore, and a random id would change at each cold start until the first write, or orphan
     * the member's chats when an old backup is restored over a migrated phone.
     */
    fun member(key: String, profileId: Uuid): Uuid = Uuid.parse(
        java.util.UUID.nameUUIDFromBytes("axon-crew-member:$key:$profileId".toByteArray(Charsets.UTF_8)).toString(),
    )
}

/**
 * His edit of a lead's model ([prior] to [next]) reaching its crew members. A member is a copy of its
 * lead made when the seat became a member (B7): for a seat with no model of its own, the lead's model
 * was copied then and stayed frozen, so a model he switched on the lead left every helper on the old
 * one. A member whose seat has no model of its own, still on the lead's old model, follows now. A
 * seat with a model of its own keeps it, even when it happens to be the lead's.
 *
 * Request headers are not copied, so nothing of them follows here: a member stores only its own, and
 * its lead's reach its requests by reference ([requestHeadersOf]), a rotated key with them.
 */
fun withCrewFollowingLead(prior: Assistant, next: Assistant, assistants: List<Assistant>): List<Assistant> {
    if (prior.id != next.id || next.isCrewMember() || prior.chatModelId == next.chatModelId) return assistants
    val seats = next.subAgents.mapNotNull { seat -> seat.linkedAssistantId?.let { it to seat } }.toMap()
    if (seats.isEmpty()) return assistants
    return assistants.map { member ->
        val seat = seats[member.id]
        if (seat == null || !member.isCrewMember() || seat.modelId != null || member.chatModelId != prior.chatModelId) return@map member
        member.copy(chatModelId = next.chatModelId)
    }
}

/** The provider a chat model id runs on (the app's default model for null); null when unknown. */
private fun Settings.providerIdOf(modelId: Uuid?): Uuid? =
    findModelById(modelId ?: chatModelId)?.findProvider(providers)?.id

/**
 * [assistantId]'s chat model set to [modelId] (the app's model picker, Telegram's /model), its crew
 * members that ran on the old one following it ([withCrewFollowingLead]).
 */
fun Settings.withAssistantModel(assistantId: Uuid, modelId: Uuid): Settings {
    val prior = assistants.firstOrNull { it.id == assistantId } ?: return this
    val next = prior.copy(chatModelId = modelId)
    return copy(assistants = withCrewFollowingLead(prior, next, assistants.map { if (it.id == assistantId) next else it }))
}

/**
 * The request headers [assistant] sends with one request to provider [providerId] (B9b fix round 4):
 * who gets a key is decided here, where the request is built, and never by copying it into another
 * assistant.
 * - An ordinary chat ([delegated] false, not a crew member): its own headers, whatever model the chat
 *   runs on, as always.
 * - A crew, sub-agent or room run ([delegated], or a crew member): its own headers only when
 *   [providerId] is the provider of its own chat model (the app's default for none). The run's model
 *   is picked elsewhere: a seat that shares its lead's memory runs as the lead on the seat's model, a
 *   sub-agent's `model_id` names any model, a room gives a member a model of its own. None of them
 *   takes the assistant's key to another provider.
 * - A crew member also gets its leads' current headers, each lead's only when [providerId] is that
 *   lead's provider (its chat model, else the app's default as it is now). A key he rotates on the
 *   lead reaches the member's next request. A header of the member's own wins over a lead's of the
 *   same name, and an earlier lead over a later one (copied leads share members).
 */
fun Settings.requestHeadersOf(assistant: Assistant, providerId: Uuid, delegated: Boolean): List<CustomHeader> {
    val member = assistant.isCrewMember()
    if (!delegated && !member) return assistant.customHeaders
    val own = if (providerIdOf(assistant.chatModelId) == providerId) assistant.customHeaders else emptyList()
    if (!member) return own
    val taken = own.mapTo(HashSet()) { it.name.lowercase() }
    val fromLeads = assistants
        .filter { lead -> lead.id != assistant.id && !lead.isCrewMember() && lead.subAgents.any { it.linkedAssistantId == assistant.id } }
        .filter { lead -> providerIdOf(lead.chatModelId) == providerId }
        .flatMap { lead -> lead.customHeaders.filter { it.name.lowercase() !in taken }.also { kept -> kept.mapTo(taken) { it.name.lowercase() } } }
    return own + fromLeads
}
