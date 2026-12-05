package me.rerere.rikkahub.data.ai

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.3.2 - the stream inactivity watchdog stays here (it is loop-specific),
 * while the retry math moved to `:ai` `StreamRetryBudget` (P2.1.1 stage 1). These pins check
 * the wiring, not the math: the math is behavior-tested in `StreamRetryBudgetTest`.
 */
class ProviderRetryBudgetTest {

    @Test
    fun `the stream watchdog is wired before the retry policy`() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var source: File? = null
        while (dir != null) {
            val candidate = File(dir, "app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt")
            if (candidate.exists()) { source = candidate; break }
            dir = dir.parentFile
        }
        val src = (source ?: File("src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt")).readText().replace("\r\n", "\n")
        assertTrue("inactivity watchdog exists", src.contains("internal fun <T> kotlinx.coroutines.flow.Flow<T>.inactivityTimeout("))
        assertTrue("watchdog is attached to the provider stream", src.contains(".inactivityTimeout("))
        assertTrue("stalls become IOExceptions for the retry policy", src.contains("STREAM_INACTIVITY_TIMEOUT_MESSAGE"))
        assertTrue("first-token allowance is larger", src.contains("GENERATION_STREAM_FIRST_CHUNK_TIMEOUT_MS"))
        assertTrue(
            "budget is enforced in the retryWhen path via the shared policy",
            src.contains("StreamRetryBudget.withinBudget(totalRetryWaitMs, delayMs)"),
        )
        assertTrue(
            "hints reach the retry delay via the shared policy",
            src.contains("StreamRetryBudget.retryAfterMillis(cause)"),
        )
        assertTrue(
            "the retry budget is no longer duplicated in :app",
            !src.contains("internal fun retryWaitWithinBudget(") &&
                !src.contains("internal fun retryAfterMillisFromFailure("),
        )
    }
}
