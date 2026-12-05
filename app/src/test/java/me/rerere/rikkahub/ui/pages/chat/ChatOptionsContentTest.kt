package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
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

    private fun render(conversation: Conversation, events: MutableList<String>) {
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides settings) {
                ChatOptionsContent(
                    conversation = conversation,
                    settings = settings,
                    onRename = { events += "rename" },
                    onSetMemoryOverride = { events += "memory:$it" },
                    onOpenRoom = { events += "room" },
                    onOpenWallpaper = { events += "wallpaper" },
                )
            }
        }
    }

    @Test
    fun `every chat option is reachable`() {
        val events = mutableListOf<String>()
        render(Conversation(assistantId = assistant.id, title = "Daily brief", messageNodes = emptyList()), events)

        compose.onNodeWithText("Rename").performClick()
        compose.onNodeWithText("Room").performClick()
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
