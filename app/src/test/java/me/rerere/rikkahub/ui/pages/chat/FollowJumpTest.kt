package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ChatErrorOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A jump (search, outline, paging back) keeps the list where it went, even mid-reply. */
class FollowJumpTest {

    @Test
    fun `a jump pauses following until the bottom or a new reply`() {
        val follow = FollowState()
        follow.onJump()
        assertFalse(follow.following)
        follow.onReachedBottom()
        assertTrue(follow.following)
        follow.onJump()
        follow.onNewReply()
        assertTrue(follow.following)
    }

    @Test
    fun `an error is an action failure unless said otherwise`() {
        assertEquals(ChatErrorOrigin.ACTION, ChatError(error = IllegalStateException("x")).origin)
    }

    @Test
    fun `a reply already running does not undo a jump when the list is rebuilt`() {
        val follow = FollowState()
        follow.onLoadingChanged(true)
        assertTrue(follow.following)
        follow.onJump()
        // The outline closing rebuilds the list mid-reply: still loading, still where it jumped.
        follow.onLoadingChanged(true)
        assertFalse(follow.following)
        follow.onLoadingChanged(false)
        follow.onLoadingChanged(true)
        assertTrue("a new reply is followed again", follow.following)
    }

    @Test
    fun `the floating assistant shows what a waiting call will run`() {
        assertEquals("""{ "command": "ls -la" }""", me.rerere.rikkahub.ui.activity.assistApprovalDetail("{\n  \"command\": \"ls -la\"\n}"))
        assertEquals(null, me.rerere.rikkahub.ui.activity.assistApprovalDetail("{}"))
        assertEquals(160, me.rerere.rikkahub.ui.activity.assistApprovalDetail("x".repeat(500))!!.length)
    }
}
