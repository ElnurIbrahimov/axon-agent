package me.rerere.rikkahub.ui.pages.assistant

import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B7c - Settings › Crew members is the assistants page on the crew tag: it is called "Crew
 * members", and a crew member is never copied (the copy would be a hidden member no lead uses).
 */
class CrewMembersPageTest {

    @Test
    fun `the page opened as Crew members is called so`() {
        assertEquals(R.string.setting_page_sub_agents, assistantPageTitle(crewOnly = true))
        assertEquals(R.string.assistant_page_title, assistantPageTitle(crewOnly = false))
    }

    @Test
    fun `a crew member is not copied, any other assistant is`() {
        assertFalse(canCopyAssistant(Assistant(name = "Scout", tags = listOf(CREW_MEMBERS_TAG_ID))))
        assertTrue(canCopyAssistant(Assistant(name = "Marianne")))
    }
}
