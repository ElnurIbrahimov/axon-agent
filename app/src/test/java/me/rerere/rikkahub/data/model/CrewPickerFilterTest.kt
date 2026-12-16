package me.rerere.rikkahub.data.model

import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * B7a hidden group: crew members work for their lead, so the pickers that start, share or switch a
 * chat leave them out, and the assistants page shows them only under their own tag chip.
 */
class CrewPickerFilterTest {

    private val work = Uuid.parse("80000000-0000-4000-8000-000000000001")
    private val axon = Assistant(id = Uuid.parse("80000000-0000-4000-8000-00000000000a"), name = "Axon", tags = listOf(work))
    private val scout = Assistant(id = Uuid.parse("80000000-0000-4000-8000-00000000000b"), name = "Scout", tags = listOf(CREW_MEMBERS_TAG_ID))
    private val vera = Assistant(id = Uuid.parse("80000000-0000-4000-8000-00000000000c"), name = "Vera")
    private val all = listOf(axon, scout, vera)

    @Test
    fun `the pickers leave the crew members out, and their tag chip`() {
        val tags = listOf(Tag(work, "Work"), Tag(CREW_MEMBERS_TAG_ID, CREW_MEMBERS_TAG_NAME))
        val settings = Settings(assistants = all, assistantTags = tags)

        assertEquals(listOf(axon, vera), settings.pickableAssistants())
        assertEquals(listOf(Tag(work, "Work")), settings.pickableTags())
    }

    @Test
    fun `the assistants page shows crew members only under their tag`() {
        assertEquals(listOf(axon, vera), assistantPageList(all, emptySet(), ""))
        assertEquals("a search does not find them either", emptyList<Assistant>(), assistantPageList(all, emptySet(), "sco"))
        assertEquals(listOf(scout), assistantPageList(all, setOf(CREW_MEMBERS_TAG_ID), ""))
        assertEquals(listOf(axon, scout), assistantPageList(all, setOf(work, CREW_MEMBERS_TAG_ID), ""))
        assertEquals(listOf(axon), assistantPageList(all, setOf(work), ""))
    }

    private val workTag = Tag(work, "Work")
    private val crewTag = Tag(CREW_MEMBERS_TAG_ID, CREW_MEMBERS_TAG_NAME)

    @Test
    fun `editing an assistant's tags can neither drop nor rename the crew tag`() {
        val stored = listOf(workTag, crewTag)

        assertEquals("dropped from the editor's list, it comes back", listOf(workTag, crewTag), keepingCrewTag(listOf(workTag), stored))
        assertEquals(
            "renamed there, it keeps its name",
            listOf(crewTag, workTag),
            keepingCrewTag(listOf(Tag(CREW_MEMBERS_TAG_ID, "Hidden ones"), workTag), stored),
        )
        assertEquals("no crew yet: nothing to keep", listOf(workTag), keepingCrewTag(listOf(workTag), listOf(workTag)))
    }

    @Test
    fun `the tag picker neither takes a member out of the crew nor puts anyone in`() {
        // B7 fix round: membership changes with a seat, never from an assistant's tag picker.
        val work = Uuid.random()
        assertEquals(listOf(work, CREW_MEMBERS_TAG_ID), keepingCrewMembership(listOf(work), isMember = true))
        assertEquals(listOf(work), keepingCrewMembership(listOf(CREW_MEMBERS_TAG_ID, work), isMember = false))
        assertEquals(listOf(work, CREW_MEMBERS_TAG_ID), keepingCrewMembership(listOf(CREW_MEMBERS_TAG_ID, work), isMember = true))
    }

    @Test
    fun `tag clean-up never strips the crew tag from the members`() {
        // The tag list lost the crew tag (a stale editor list): clean-up used to drop its id from every member.
        val lost = Settings(assistants = all, assistantTags = listOf(workTag))
        val cleaned = lost.withoutUnusedTags()

        assertEquals(listOf(CREW_MEMBERS_TAG_ID), cleaned.assistants.single { it.id == scout.id }.tags)
        assertEquals("listed again under its own name", listOf(workTag, crewTag), cleaned.assistantTags)
        assertEquals(listOf(axon, vera), cleaned.pickableAssistants())
        // Unknown ids and unused tags still go.
        val stray = Uuid.parse("80000000-0000-4000-8000-0000000000ff")
        val messy = Settings(
            assistants = listOf(axon.copy(tags = listOf(work, stray)), vera),
            assistantTags = listOf(workTag, crewTag, Tag(Uuid.parse("80000000-0000-4000-8000-0000000000ee"), "Unused")),
        )
        val tidy = messy.withoutUnusedTags()
        assertEquals(listOf(work), tidy.assistants.first().tags)
        assertEquals("no member carries it: it goes like any unused tag", listOf(workTag), tidy.assistantTags)
        val clean = Settings(assistants = all, assistantTags = listOf(workTag, crewTag))
        assertEquals("nothing to do", clean, clean.withoutUnusedTags())
    }

    @Test
    fun `a drag on the page keeps the hidden members, after the ones he sees`() {
        val shown = assistantPageList(all, emptySet(), "")
        val dragged = listOf(shown[1], shown[0])

        assertEquals(listOf(vera, axon, scout), reorderedAssistants(all, dragged))
    }
}
