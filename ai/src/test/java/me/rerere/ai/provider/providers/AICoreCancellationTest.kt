package me.rerere.ai.provider.providers

import kotlin.coroutines.cancellation.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The on-device (AICore) provider caught every Throwable around the model calls and rethrew it as
 * an "AICore failed" error, including the cancellation sent when the user stops a reply: stopping
 * showed an error, and structured cancellation was broken for the caller.
 */
class AICoreCancellationTest {

    @Test
    fun `stopping a reply stays a cancellation`() {
        val stop = CancellationException("user stopped")
        assertSame(stop, aiCoreFailure(stop) { "translated" })
    }

    @Test
    fun `other failures become the AICore error message`() {
        val failure = aiCoreFailure(RuntimeException("binder died")) { "Gemini Nano is not ready" }
        assertTrue(failure is IllegalStateException)
        assertEquals("Gemini Nano is not ready", failure.message)
    }
}
