package me.rerere.rikkahub.data.ai.tools.local

import android.graphics.Bitmap
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.service.RikkaAccessibilityService.ScreenshotOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenshotToolTest {

    @Test
    fun `take_screenshot returns service-not-active when offline`() {
        val tool = takeScreenshotTool(NULL_CONTEXT)
        val result = execTool(tool, """{}""")
        assertTrue(
            "expected service-not-active envelope, got: $result",
            result.contains("AccessibilityService not active")
        )
    }

    @Test
    fun `take_screenshot accepts display_id param`() {
        val tool = takeScreenshotTool(NULL_CONTEXT)
        val result = execTool(tool, """{"display_id":1}""")
        // Service is offline in JVM tests — still returns the not-active envelope, no validation error.
        assertTrue(result.contains("AccessibilityService not active"))
    }

    @Test
    fun `a rate-limited capture is retried once after a wait`() = runBlocking {
        // The platform refuses a second screenshot within about a second ("rate_limited"),
        // e.g. right after the approval card took its own; the tool used to give up.
        val success = ScreenshotOutcome.Success(ghostOf(Bitmap::class.java))
        val outcomes = ArrayDeque(listOf(ScreenshotOutcome.Failure("rate_limited"), success))
        val waits = mutableListOf<Long>()
        var calls = 0
        val result = captureWithRateLimitRetry(
            capture = { calls++; outcomes.removeFirst() },
            wait = { waits += it },
        )
        assertSame(success, result)
        assertEquals(2, calls)
        assertEquals(listOf(1_100L), waits)
    }

    @Test
    fun `any other failure is not retried`() = runBlocking {
        val noAccess = ScreenshotOutcome.Failure("no_access")
        val waits = mutableListOf<Long>()
        var calls = 0
        val result = captureWithRateLimitRetry(capture = { calls++; noAccess }, wait = { waits += it })
        assertSame(noAccess, result)
        assertEquals(1, calls)
        assertEquals(emptyList<Long>(), waits)
    }
}
