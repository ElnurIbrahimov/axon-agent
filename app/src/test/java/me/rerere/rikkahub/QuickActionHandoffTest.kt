package me.rerere.rikkahub

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C29 (L17) - the in-process handoff that lets own-surface launches (QS tiles,
 * quick-ask window, widget voice) pass the caller gate on API <= 33, where no caller is
 * attributable. Single-shot, exact-match, action-bound.
 */
class QuickActionHandoffTest {

    @Test
    fun `a matching claim consumes the handoff exactly once`() {
        val nonce = QuickActionHandoff.arm(ACTION_VOICE)
        assertTrue(QuickActionHandoff.claim(ACTION_VOICE, nonce))
        assertFalse("single-shot", QuickActionHandoff.claim(ACTION_VOICE, nonce))
    }

    @Test
    fun `claims are action-bound and nonce-bound`() {
        val nonce = QuickActionHandoff.arm(ACTION_NEW_CHAT)
        assertFalse("wrong action", QuickActionHandoff.claim(ACTION_VOICE, nonce))
        assertFalse("wrong nonce", QuickActionHandoff.claim(ACTION_NEW_CHAT, "forged"))
        // the failed claims left it armed
        assertTrue(QuickActionHandoff.claim(ACTION_NEW_CHAT, nonce))
    }

    @Test
    fun `nulls never claim and nonces are unique`() {
        assertFalse(QuickActionHandoff.claim(null, "x"))
        assertFalse(QuickActionHandoff.claim(ACTION_VOICE, null))
        val a = QuickActionHandoff.arm(ACTION_VOICE)
        val b = QuickActionHandoff.arm(ACTION_VOICE)
        assertNotEquals(a, b)
        // last arm wins (single pending pair)
        assertTrue(QuickActionHandoff.claim(ACTION_VOICE, b))
    }
}
