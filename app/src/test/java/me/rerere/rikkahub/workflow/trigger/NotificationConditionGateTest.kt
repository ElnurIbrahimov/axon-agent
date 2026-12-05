package me.rerere.rikkahub.workflow.trigger

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The notification smart filter's decision rule: the judge is consulted only when a condition is
 * set, and when it cannot answer the notification does NOT match.
 *
 * It used to fail open, so a condition like "only messages from my boss" matched every
 * notification whenever the model was missing, rate-limited, slow or unparseable - and a
 * workflow can run recorded UI automation, not just post a notification. The user is told once
 * that the filter is unavailable (NotificationConditionEvaluatorImpl).
 */
class NotificationConditionGateTest {

    @Test
    fun `no condition means classic filters decide`() = runBlocking {
        assertTrue(passesLlmCondition(null, null, "pkg", "t", "x"))
        assertTrue(passesLlmCondition("", null, "pkg", "t", "x"))
        assertTrue(passesLlmCondition("   ", null, "pkg", "t", "x"))
    }

    @Test
    fun `missing evaluator with a condition does not fire`() = runBlocking {
        assertFalse(passesLlmCondition("important only", null, "pkg", "t", "x"))
    }

    @Test
    fun `evaluator failures do not fire`() = runBlocking {
        val throwing = NotificationConditionEvaluator { _, _, _, _ -> throw IllegalStateException("boom") }
        assertFalse(passesLlmCondition("important only", throwing, "pkg", "t", "x"))
    }

    @Test
    fun `evaluator verdict is honored when it answers`() = runBlocking {
        val yes = NotificationConditionEvaluator { _, _, _, _ -> true }
        val no = NotificationConditionEvaluator { _, _, _, _ -> false }
        assertTrue(passesLlmCondition("important only", yes, "pkg", "t", "x"))
        assertFalse(passesLlmCondition("important only", no, "pkg", "t", "x"))
    }

    @Test
    fun `evaluator sees the notification fields`() = runBlocking {
        var seen: Triple<String?, String?, String?>? = null
        val capture = NotificationConditionEvaluator { _, pkg, title, text ->
            seen = Triple(pkg, title, text)
            true
        }
        passesLlmCondition("c", capture, "com.app", "Title", "Text")
        assertTrue(seen == Triple("com.app", "Title", "Text"))
    }
}
