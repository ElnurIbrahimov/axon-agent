package me.rerere.rikkahub.ui.pages.assistant.detail

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** An assistant's room role can be typed on its Basic page and is saved on the assistant. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AssistantRoomRoleItemTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `typing a role saves it on the assistant`() {
        var saved: Assistant? = null
        compose.setContent {
            MaterialTheme {
                AssistantRoomRoleItem(assistant = Assistant(name = "Rex"), onUpdate = { saved = it })
            }
        }

        compose.onNodeWithText("Role in a crew").assertExists()
        compose.onNode(hasSetTextAction()).performTextInput("Travel planner")

        assertEquals("Travel planner", saved?.roomRole)
        assertEquals("Rex", saved?.name)
    }

    @Test
    fun `a pasted role stays on one line and is capped like the room prompts`() {
        assertEquals("a b c", roomRoleInput("a\nb\r\nc"))
        assertEquals(ROOM_ROLE_MAX_CHARS, roomRoleInput("x".repeat(500)).length)
    }
}
