package me.rerere.rikkahub.ui.components.message

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

/** Calm messages (no header unless the model changes) and versions as pages (dots, swipe). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CalmMessagesTest {

    @get:Rule
    val compose = createComposeRule()

    private val deepSeek = Uuid.random()
    private val opus = Uuid.random()

    @Test
    fun `a reply names its model only when the model changes`() {
        assertFalse("the first reply: the header names the model", modelChangeVisible(null, deepSeek))
        assertFalse("same model as before", modelChangeVisible(deepSeek, deepSeek))
        assertTrue("switched to another model", modelChangeVisible(deepSeek, opus))
        assertFalse("a reply with no model recorded", modelChangeVisible(deepSeek, null))
    }

    @Test
    fun `with the defaults a message has no line above it`() {
        fun header(role: MessageRole, inRoom: Boolean = false, changed: Boolean = false, name: Boolean = false, avatar: Boolean = false) =
            messageHeaderVisible(role, inRoom, showUserAvatar = avatar, showModelIcon = false, showModelName = name, modelChanged = changed)

        assertFalse(header(MessageRole.USER))
        assertFalse(header(MessageRole.ASSISTANT))
        assertTrue("a new model is named once", header(MessageRole.ASSISTANT, changed = true))
        assertFalse("a room names its speaker in the run row, not in the message", header(MessageRole.ASSISTANT, inRoom = true))
        assertFalse("even with the model name switched on", header(MessageRole.ASSISTANT, inRoom = true, name = true))
        assertTrue("the owner switched the model name on", header(MessageRole.ASSISTANT, name = true))
        assertTrue("the owner switched the avatar on", header(MessageRole.USER, avatar = true))
    }

    @Test
    fun `a sideways drag turns to the version on that side, if there is one`() {
        assertEquals(2, versionSwipeTarget(index = 1, count = 3, dx = -120f))
        assertEquals(0, versionSwipeTarget(index = 1, count = 3, dx = 120f))
        assertNull("no earlier version: the drag is left to the drawer", versionSwipeTarget(index = 0, count = 3, dx = 120f))
        assertNull("no later version", versionSwipeTarget(index = 2, count = 3, dx = -120f))
    }

    @Test
    fun `only a clearly sideways drag is a page turn`() {
        assertTrue(versionSwipeClaims(dx = -40f, dy = 10f))
        assertFalse("a diagonal drag stays the list's scroll", versionSwipeClaims(dx = -40f, dy = 30f))
        assertFalse(versionSwipeClaims(dx = 5f, dy = 40f))
        assertTrue(versionSwipePast(total = -80f, threshold = 72f, forward = true))
        assertFalse("pulled back under the threshold", versionSwipePast(total = -60f, threshold = 72f, forward = true))
        assertFalse("past the threshold the other way", versionSwipePast(total = 80f, threshold = 72f, forward = true))
    }

    @Test
    fun `versions show as dots and read out as their place`() {
        assertFalse(versionDotsShown(1))
        assertTrue(versionDotsShown(3))
        assertFalse("too many to count at a glance", versionDotsShown(9))
        val node = MessageNode(
            messages = listOf(UIMessage.assistant("one"), UIMessage.assistant("two"), UIMessage.assistant("three")),
            selectIndex = 1,
        )
        compose.setContent { MaterialTheme { ChatMessageBranchSelector(node = node, onUpdate = {}) } }

        compose.onNodeWithContentDescription("Version 2 of 3").assertExists()
        compose.onNodeWithText("2/3").assertDoesNotExist()
    }
}
