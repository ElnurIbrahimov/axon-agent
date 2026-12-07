package me.rerere.rikkahub.utils

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A Stop must stop: a catch-all around a suspending read used to turn the caller's own
 * cancellation into an ordinary failure, so a stopped run went on and recorded a failed step.
 */
class CancellableCatchingTest {

    @Test
    fun `a value and a plain error come back as a result`() = runBlocking {
        assertEquals(3, cancellableCatching { 3 }.getOrNull())
        val failed = cancellableCatching<Int> { error("broken pipe") }
        assertTrue(failed.exceptionOrNull().toString(), failed.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun `an inner timeout stays a failure while the caller runs on`() = runBlocking {
        val timedOut = cancellableCatching { withTimeout(10) { delay(5_000) } }

        assertTrue(timedOut.exceptionOrNull().toString(), timedOut.exceptionOrNull() is TimeoutCancellationException)
        assertTrue("the caller is still live", isActive)
    }

    @Test
    fun `a stopped caller is stopped, not handed a failure`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        var handedBack: Result<*>? = null
        val job = launch(Dispatchers.Default) {
            handedBack = cancellableCatching {
                entered.complete(Unit)
                awaitCancellation()
            }
        }

        withTimeout(20_000) { entered.await() }
        job.cancelAndJoin()

        assertNull("the caller ended at the stop instead of seeing a failure", handedBack)
        assertTrue(job.isCancelled)
    }

    @Test
    fun `cleanup under NonCancellable still gets its failure`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        var cleanup: Result<*>? = null
        val job = launch(Dispatchers.Default) {
            try {
                entered.complete(Unit)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { cleanup = cancellableCatching { error("disk full") } }
            }
        }

        withTimeout(20_000) { entered.await() }
        job.cancelAndJoin()

        assertTrue(cleanup.toString(), cleanup?.exceptionOrNull() is IllegalStateException)
    }
}
