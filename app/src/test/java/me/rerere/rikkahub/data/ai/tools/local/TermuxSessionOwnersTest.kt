package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.exec.ExecJob
import me.rerere.rikkahub.data.ai.exec.ExecStatus
import me.rerere.rikkahub.data.ai.exec.ExecSurface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A session opened in one chat cannot be driven, read, listed or killed from another. */
class TermuxSessionOwnersTest {

    private fun session(name: String, conv: String?, status: ExecStatus = ExecStatus.RUNNING) = ExecJob(
        id = "ex_$name", conversationId = conv, surface = ExecSurface.TERMUX_SESSION, command = "ssh host",
        startedAtMs = 0L, status = status, handle = name,
    )

    private val jobs = listOf(session("rk_a1", "chatA"), session("rk_b1", "chatB"), session("rk_old", "chatA", ExecStatus.STOPPED))

    @Test
    fun `only the opening chat may use a session`() {
        assertTrue(TermuxSessionOwners.mayUse("rk_a1", "chatA", jobs))
        assertFalse(TermuxSessionOwners.mayUse("rk_a1", "chatB", jobs))
        assertFalse(TermuxSessionOwners.mayUse("rk_b1", "chatA", jobs))
    }

    @Test
    fun `the user's own tmux sessions are never touched`() {
        assertFalse(TermuxSessionOwners.mayUse("main", "chatA", jobs))
        assertFalse(TermuxSessionOwners.mayUse("0", null, jobs))
    }

    @Test
    fun `a caller with no chat is not judged`() {
        assertTrue(TermuxSessionOwners.mayUse("rk_b1", null, jobs))
    }

    @Test
    fun `names tmux would resolve to another chat's session are refused`() {
        // tmux takes `-t` by prefix, pattern and `name:window`: none of these is a session chatA owns.
        for (name in listOf("rk_", "rk_b", "rk_b*", "rk_b1:0", "rk_b1.0", "rk_legacy")) {
            assertFalse(name, TermuxSessionOwners.mayUse(name, "chatA", jobs))
        }
    }

    @Test
    fun `an incognito session belongs to its chat too`() {
        TermuxSessionOwners.rememberIncognito("rk_inc1", "chatI")
        assertTrue(TermuxSessionOwners.mayUse("rk_inc1", "chatI", jobs))
        assertFalse(TermuxSessionOwners.mayUse("rk_inc1", "chatA", jobs))
        assertEquals(listOf("rk_inc1"), TermuxSessionOwners.sessionsOf("chatI", jobs))
    }

    @Test
    fun `deleting a chat names only its live sessions`() {
        assertEquals(listOf("rk_a1"), TermuxSessionOwners.sessionsOf("chatA", jobs))
        assertEquals(emptyList<String>(), TermuxSessionOwners.sessionsOf("chatZ", jobs))
    }
}
