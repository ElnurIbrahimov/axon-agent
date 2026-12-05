package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** On send, the question moves to the top and the answer writes below it without chasing it. */
class PinQuestionTest {

    @Test
    fun `the newest question is the one pinned`() {
        val roles = listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER)
        assertEquals(2, pinnedQuestionIndex(roles))
        assertEquals(2, pinnedQuestionIndex(roles + MessageRole.ASSISTANT))
        assertNull(pinnedQuestionIndex(listOf(MessageRole.ASSISTANT)))
    }

    @Test
    fun `a pinned question stops following until the owner moves`() {
        val follow = FollowState()
        follow.onPinQuestion()
        assertTrue(follow.pinned)
        assertFalse(follow.following)
        // The spacer keeps the list at its bottom: that must not resume chasing the stream.
        follow.onReachedBottom()
        assertFalse(follow.following)
        // A drag unpins; coming back to the bottom follows again.
        follow.onUserDragTowardOlder()
        assertFalse(follow.pinned)
        follow.onReachedBottom()
        assertTrue(follow.following)
        // The jump pill also ends the pin.
        follow.onPinQuestion()
        follow.onJumpToLatest()
        assertFalse(follow.pinned)
        assertTrue(follow.following)
    }

    @Test
    fun `only a new question is pinned, found by id`() {
        val q1 = kotlin.uuid.Uuid.random()
        val a1 = kotlin.uuid.Uuid.random()
        val q2 = kotlin.uuid.Uuid.random()
        val before = listOf(q1 to MessageRole.USER, a1 to MessageRole.ASSISTANT)
        assertEquals(q1, lastUserGroupId(before))
        assertEquals(q2, lastUserGroupId(before + (q2 to MessageRole.USER)))
        assertNull(lastUserGroupId(listOf(a1 to MessageRole.ASSISTANT)))
    }

    @Test
    fun `the turn ending frees the list`() {
        val follow = FollowState()
        follow.onPinQuestion()
        follow.onTurnEnded()
        follow.onReachedBottom()
        assertTrue(follow.following)
    }
}
