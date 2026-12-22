package me.rerere.tts.provider.providers

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Each finished utterance reaches the request that asked for it, whenever and from wherever the engine says so. */
class UtteranceWaitersTest {

    private val waiters = UtteranceWaiters()

    private fun errorOf(block: suspend () -> Unit): Throwable? = runBlocking { runCatching { block() }.exceptionOrNull() }

    @Test
    fun `an answer that comes before the start call has returned is not missed`() = runBlocking {
        waiters.await("a", timeoutMs = 5_000) {
            waiters.finished("a")
            true
        }
        assertEquals(0, waiters.count)
    }

    @Test
    fun `an answer from the engine's own thread ends only its own wait`() = runBlocking {
        val started = CountDownLatch(2)
        val a = async(Dispatchers.IO) { waiters.await("a", 10_000) { started.countDown(); true } }
        val b = async(Dispatchers.IO) { runCatching { waiters.await("b", 10_000) { started.countDown(); true } }.exceptionOrNull() }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        thread {
            waiters.finished("nobody")
            waiters.finished(null)
            waiters.failed("b", -4)
        }
        val failure = b.await()
        assertTrue(failure.toString(), failure is IOException && failure !is VoiceEngineStuckException && "-4" in failure.message!!)
        assertTrue("the other one still waits", a.isActive)
        thread { waiters.finished("a") }
        a.await()
        assertEquals(0, waiters.count)
    }

    @Test
    fun `a wait ends with an error when the engine never answers or never starts`() {
        assertTrue(errorOf { waiters.await("a", timeoutMs = 50) { true } } is VoiceEngineStuckException)
        assertTrue(errorOf { waiters.await("b", timeoutMs = 50) { false } } is VoiceEngineStuckException)
        assertEquals("no waiter stays behind", 0, waiters.count)
        // The answer that comes after all is nobody's.
        waiters.finished("a")
    }

    @Test
    fun `a cancelled wait leaves nothing behind`() = runBlocking {
        val started = CountDownLatch(1)
        val job = launch(Dispatchers.IO) { waiters.await("a", 60_000) { started.countDown(); true } }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertEquals(0, waiters.count)
    }

    @Test
    fun `whoever waits for an engine that is shut down hears so at once`() = runBlocking {
        val started = CountDownLatch(1)
        val waiting = async(Dispatchers.IO) { runCatching { waiters.await("a", 60_000) { started.countDown(); true } }.exceptionOrNull() }
        assertTrue(started.await(10, TimeUnit.SECONDS))
        waiters.abandon()
        assertTrue(waiting.await() is VoiceEngineStuckException)
    }
}
