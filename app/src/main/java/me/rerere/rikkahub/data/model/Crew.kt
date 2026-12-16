package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.datastore.Settings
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
