package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The chat follows a streaming reply until the user scrolls away, and again once they come back. */
class FollowStateTest {

    @Test
    fun `dragging toward older messages stops following, reaching the bottom resumes it`() {
        val follow = FollowState()
        assertTrue(follow.following)
        follow.onUserDragTowardOlder()
        assertFalse(follow.following)
        follow.onReachedBottom()
        assertTrue(follow.following)
    }

    @Test
    fun `a new reply or the jump pill resume following`() {
        val follow = FollowState()
        follow.onUserDragTowardOlder()
        follow.onNewReply()
        assertTrue(follow.following)
        follow.onUserDragTowardOlder()
        follow.onJumpToLatest()
        assertTrue(follow.following)
    }

    @Test
    fun `reaching bottom after the answer overflows resumes following`() {
        val follow = FollowState()
        follow.onPinQuestion()
        // The answer still fits: the spacer holds the list at its end, the pin stays.
        follow.onUserDragTowardNewer()
        follow.onReachedBottom(answerOverflows = false)
        assertTrue(follow.pinned)
        assertFalse(follow.following)
        // The answer has grown past the screen and he dragged down to its end: follow the rest.
        follow.onReachedBottom(answerOverflows = true)
        assertFalse(follow.pinned)
        assertTrue(follow.following)
    }

    @Test
    fun `an overflowing pinned answer is not followed until he drags to its end`() {
        val follow = FollowState()
        follow.onPinQuestion()
        // The list coming to rest at the end by itself does not take the question away.
        follow.onReachedBottom(answerOverflows = true)
        assertTrue(follow.pinned)
        assertFalse(follow.following)
        // A drag toward newer text from a previous turn does not count for this one.
        follow.onUserDragTowardNewer()
        follow.onTurnEnded()
        follow.onPinQuestion()
        follow.onReachedBottom(answerOverflows = true)
        assertTrue(follow.pinned)
    }
}
