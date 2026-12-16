package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.CREW_MEMBERS_TAG_ID
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.subagent.SubAgentProfile
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The chat's own options (opened from its title) reach rename, memory, room and wallpaper. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatOptionsContentTest {

    @get:Rule
    val compose = createComposeRule()

    private val settings = Settings.dummy()
    private val assistant = settings.assistants.first()

    private fun render(
        conversation: Conversation,
        events: MutableList<String>,
        settings: Settings = this.settings,
        onAddCrewMember: (() -> Unit)? = null,
    ) {
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides settings) {
                ChatOptionsContent(
                    conversation = conversation,
                    settings = settings,
                    onRename = { events += "rename" },
                    onSetMemoryOverride = { events += "memory:$it" },
                    onOpenRoom = { events += "room" },
                    onOpenWallpaper = { events += "wallpaper" },
                    onAddCrewMember = onAddCrewMember,
                )
            }
        }
    }

    @Test
    fun `a 1-1 chat with no crew adds a crew member from the crew chat row`() {
        val events = mutableListOf<String>()
        render(Conversation(assistantId = assistant.id, messageNodes = emptyList()), events, onAddCrewMember = { events += "add" })

        compose.onNodeWithText("Add a crew member").assertExists()
        compose.onNodeWithText("Crew chat").performClick()
        assertEquals(listOf("add"), events)
    }

    @Test
    fun `a 1-1 chat with a crew brings it in from the crew chat row`() {
        val scout = Assistant(name = "Scout", tags = listOf(CREW_MEMBERS_TAG_ID))
        val lead = assistant.copy(subAgents = listOf(SubAgentProfile(name = "Scout", linkedAssistantId = scout.id)))
        val withCrew = settings.copy(assistants = settings.assistants.map { if (it.id == lead.id) lead else it } + scout)
        val events = mutableListOf<String>()
        render(Conversation(assistantId = lead.id, messageNodes = emptyList()), events, withCrew, onAddCrewMember = { events += "add" })

        compose.onNodeWithText("Bring the crew in").assertExists()
        compose.onNodeWithText("Crew chat").performClick()
        assertEquals(listOf("room"), events)
    }

    @Test
    fun `every chat option is reachable`() {
        val events = mutableListOf<String>()
        render(Conversation(assistantId = assistant.id, title = "Daily brief", messageNodes = emptyList()), events)

        compose.onNodeWithText("Rename").performClick()
        compose.onNodeWithText("Crew chat").performClick()
        compose.onNodeWithText("Wallpaper").performClick()

        assertEquals(listOf("rename", "room", "wallpaper"), events)
    }

    @Test
    fun `the memory switch overrides the assistant, and switching back inherits again`() {
        val events = mutableListOf<String>()
        render(Conversation(assistantId = assistant.id, messageNodes = emptyList()), events)
        compose.onNodeWithText("Memory for this chat").performClick()
        assertEquals(listOf("memory:${!assistant.enableMemory}"), events)
    }

    @Test
    fun `switching an override back to the assistant's value clears it`() {
        val events = mutableListOf<String>()
        render(
            Conversation(
                assistantId = assistant.id,
                messageNodes = emptyList(),
                memoryEnabled = !assistant.enableMemory,
            ),
            events,
        )
        compose.onNodeWithText("Memory for this chat").performClick()
        assertEquals(listOf("memory:null"), events)
    }
}
