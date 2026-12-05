package me.rerere.rikkahub.ui.pages.chat

import kotlin.uuid.Uuid
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.service.AppOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every delegated task wrote a "[Sub-agent] …" chat into the drawer's Recents, burying the
 * owner's own chats. They are machinery (the Runs page lists them); scheduled-job chats are not
 * hidden, because the owner reads a job's result there.
 */
class DrawerHidesSubAgentChatsTest {

    private fun chat(title: String) = Conversation(assistantId = Uuid.random(), title = title, messageNodes = emptyList())

    @Test
    fun `sub-agent and scratch chats are left out of the drawer`() {
        val titles = listOf(
            "Trip to Baku",
            "[Sub-agent] research hotels",
            "[Scheduled] Morning brief",
            "[Forge draft] new skill",
            "[Skill test] agent-core",
            "Notes on [Sub-agent] runs",
        )
        assertEquals(
            listOf("Trip to Baku", "[Scheduled] Morning brief", "Notes on [Sub-agent] runs"),
            titles.map(::chat).filter(::showsInDrawer).map { it.title },
        )
    }

    @Test
    fun `the drawer rule hides sub-agents but keeps scheduled runs`() {
        assertTrue(AppOrigin.isHiddenFromDrawer("[Sub-agent] summarise"))
        assertFalse(AppOrigin.isHiddenFromDrawer("[Scheduled] Daily digest"))
        assertFalse(AppOrigin.isHiddenFromDrawer("[External] hello"))
        // The same chats still count as machine-made for memory and recents queries.
        assertTrue(AppOrigin.isMachineChatTitle("[Sub-agent] summarise"))
    }
}
