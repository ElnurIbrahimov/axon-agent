package me.rerere.rikkahub.ui.hooks

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** Editing an old message used to overwrite the draft being typed; it comes back now. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ChatInputEditDraftTest {

    @Test
    fun `cancelling an edit brings the draft back`() {
        val state = ChatInputState()
        state.setMessageText("half-typed question")
        state.startEditing(Uuid.random(), listOf(UIMessagePart.Text("old message")))
        assertTrue(state.isEditing())
        assertEquals("old message", state.textContent.text.toString())

        state.clearInput()

        assertFalse(state.isEditing())
        assertEquals("half-typed question", state.textContent.text.toString())
    }

    @Test
    fun `a second edit keeps the original draft, and a normal send clears everything`() {
        val state = ChatInputState()
        state.setMessageText("draft")
        state.startEditing(Uuid.random(), listOf(UIMessagePart.Text("first")))
        state.startEditing(Uuid.random(), listOf(UIMessagePart.Text("second")))
        state.clearInput()
        assertEquals("draft", state.textContent.text.toString())

        state.clearInput()
        assertEquals("", state.textContent.text.toString())
    }
}
