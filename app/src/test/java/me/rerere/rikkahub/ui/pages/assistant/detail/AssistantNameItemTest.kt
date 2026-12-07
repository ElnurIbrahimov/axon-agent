package me.rerere.rikkahub.ui.pages.assistant.detail

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The assistant's name field keeps every typed letter while the stored assistant has not caught
 * up yet (the settings file is written before the new name comes back).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AssistantNameItemTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `two letters typed before the stored name changes are both shown and saved`() {
        val saved = mutableListOf<String>()
        // The stored assistant stays "Sam" the whole time, as it does while the write is pending.
        val stored = Assistant(name = "Sam")
        compose.setContent {
            MaterialTheme {
                AssistantNameItem(assistant = stored, onRename = { saved += it })
            }
        }

        compose.onNodeWithText("Assistant name").assertExists()
        compose.onNode(hasSetTextAction()).performTextInput("x")
        compose.onNode(hasSetTextAction()).performTextInput("y")

        assertEquals(2, saved.size)
        val last = saved.last()
        assertTrue("both letters kept in order: $last", last == "xySam" || last == "Samxy")
        compose.onNode(hasSetTextAction()).assert(hasText(last))
    }

    @Test
    fun `the role field keeps every typed letter too`() {
        val saved = mutableListOf<Assistant>()
        val stored = Assistant(name = "Dana")
        compose.setContent {
            MaterialTheme {
                AssistantRoomRoleItem(assistant = stored, onUpdate = { saved += it })
            }
        }

        compose.onNode(hasSetTextAction()).performTextInput("a")
        compose.onNode(hasSetTextAction()).performTextInput("b")

        assertEquals("ab", saved.last().roomRole)
        assertEquals("Dana", saved.last().name)
        compose.onNode(hasSetTextAction()).assert(hasText("ab"))
    }
}
