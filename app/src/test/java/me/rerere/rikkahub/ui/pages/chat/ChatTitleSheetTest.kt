package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The slim header's actions live in the title sheet: search, ask the panel, share, export, pin, lock, delete. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h1000dp")
class ChatTitleSheetTest {

    @get:Rule
    val compose = createComposeRule()

    private val settings = Settings.dummy()
    private val assistant = settings.assistants.first()

    @Test
    fun `the actions that left the header are reachable from the title sheet`() {
        val events = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides settings) {
                ChatOptionsContent(
                    conversation = Conversation(assistantId = assistant.id, title = "Daily brief", messageNodes = emptyList()),
                    settings = settings,
                    onRename = {},
                    onSetMemoryOverride = {},
                    onOpenRoom = {},
                    onOpenWallpaper = {},
                    onSearch = { events += "search" },
                    onAskPanel = { events += "panel" },
                    onShare = { events += "share" },
                    onExport = { events += "export" },
                    onTogglePin = { events += "pin" },
                    onLock = { events += "lock" },
                    onDelete = { events += "delete" },
                )
            }
        }

        listOf("Search", "Ask the panel", "Share", "Export", "Pin chat", "Lock chat", "Delete").forEach {
            compose.onNodeWithText(it).performClick()
        }

        assertEquals(listOf("search", "panel", "share", "export", "pin", "lock", "delete"), events)
    }

    @Test
    fun `an action left out is not offered`() {
        compose.setContent {
            CompositionLocalProvider(LocalSettings provides settings) {
                ChatOptionsContent(
                    conversation = Conversation(assistantId = assistant.id, messageNodes = emptyList()),
                    settings = settings,
                    onRename = {},
                    onSetMemoryOverride = {},
                    onOpenRoom = {},
                    onOpenWallpaper = {},
                    onAskPanel = {},
                )
            }
        }

        compose.onNodeWithText("Ask the panel").assertExists()
        compose.onNodeWithText("Search").assertDoesNotExist()
        compose.onNodeWithText("Delete").assertDoesNotExist()
    }

    @Test
    fun `a shared chat reads as who said what`() {
        val text = chatShareText(
            title = "Weekend",
            messages = listOf(
                UIMessage.system("You are helpful."),
                UIMessage.user("Where is İlqar?"),
                UIMessage.assistant("In Baku."),
                UIMessage.assistant(""),
            ),
            userLabel = "You",
            assistantLabel = { "Marianne" },
        )

        assertEquals("Weekend\n\nYou:\nWhere is İlqar?\n\nMarianne:\nIn Baku.", text)
    }
}
