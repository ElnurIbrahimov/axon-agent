package me.rerere.llamacpp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * The provider set its "speeds checked" flag before the check of the llama.cpp build ran: a turn
 * that came meanwhile read or wrote speeds learnt on another build, and a check whose write failed
 * never ran again in the process. [OneTimeCheck] is that check now.
 */
class OneTimeCheckTest {

    @Test
    fun `a caller that comes while the check runs waits for it`() = runTest {
        val written = CompletableDeferred<Unit>()
        var runs = 0
        val check = OneTimeCheck {
            runs++
            written.await()
        }
        launch { check.run() }
        runCurrent()
        var secondDone = false
        launch {
            check.run()
            secondDone = true
        }
        runCurrent()

        assertFalse("the second caller waits for the check", secondDone)
        written.complete(Unit)
        runCurrent()
        assertTrue(secondDone)
        assertEquals("it ran once", 1, runs)
    }

    @Test
    fun `a check that failed runs again on the next call, and one that passed never again`() {
        var runs = 0
        val check = OneTimeCheck {
            runs++
            if (runs == 1) throw IOException("Mara's settings could not be written")
        }

        assertThrows(IOException::class.java) { runBlocking { check.run() } }
        runBlocking { check.run() }
        runBlocking { check.run() }

        assertEquals("the failed check ran again, then never", 2, runs)
    }
}
