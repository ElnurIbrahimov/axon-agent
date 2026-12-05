package me.rerere.rikkahub.workflow.trigger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 D9-18 - the notification judge is one LLM call per posted notification; this budget
 * is what keeps a chatty app (or a broken provider) from turning that into a per-notification
 * cost. Fail-closed semantics live in the evaluator; the budget only decides when NOT to call.
 */
class NotificationJudgeBudgetTest {

    private var clock = 1_000_000L

    private fun budget() = NotificationJudgeBudget(
        maxPerMinute = 3,
        maxConsecutiveFailures = 2,
        failureCooldownMs = 60_000L,
        cacheTtlMs = 30_000L,
        now = { clock },
    )

    @Test
    fun `a repeated notification reuses its verdict`() {
        val b = budget()
        val key = NotificationJudgeBudget.signature("important", "com.app", "Title", "Body")
        assertNull(b.cached(key))
        b.recordSuccess(key, verdict = false)
        assertEquals(false, b.cached(key))
        clock += 29_000
        assertEquals(false, b.cached(key))
        clock += 2_000
        assertNull("verdict must expire", b.cached(key))
    }

    @Test
    fun `the signature separates notifications and conditions`() {
        val a = NotificationJudgeBudget.signature("important", "com.app", "Title", "Body")
        val b = NotificationJudgeBudget.signature("urgent", "com.app", "Title", "Body")
        val c = NotificationJudgeBudget.signature("important", "com.other", "Title", "Body")
        assertTrue(a != b && a != c && b != c)
    }

    @Test
    fun `the minute budget stops calls and recovers`() {
        val b = budget()
        repeat(3) { assertTrue("call ${it + 1} must be allowed", b.allowCall()) }
        assertFalse("fourth call in the same minute must be refused", b.allowCall())
        clock += 60_000
        assertTrue(b.allowCall())
    }

    @Test
    fun `consecutive failures trip a cooldown`() {
        val b = budget()
        b.recordFailure()
        assertFalse(b.isTripped())
        b.recordFailure()
        assertTrue(b.isTripped())
        assertFalse("a tripped judge must not call", b.allowCall())
        clock += 60_001
        assertFalse(b.isTripped())
        assertTrue(b.allowCall())
    }

    @Test
    fun `a success clears the consecutive failure count`() {
        val b = budget()
        b.recordFailure()
        b.recordSuccess("k", true)
        b.recordFailure()
        assertFalse("one failure after a success must not trip", b.isTripped())
    }
}
