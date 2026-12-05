package me.rerere.rikkahub.workflow.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric for android.util.Log in the code under test.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OneAtATimeTest {

    @Test
    fun `a second tap on Run now while a run is going does not start another run`() = runBlocking {
        val gate = OneAtATime()
        val release = CompletableDeferred<Unit>()
        var runs = 0
        val first = async { gate.run { runs++; release.await(); "done" } }
        yield()
        val second = gate.run { runs++; "again" }
        assertTrue(gate.busy)
        release.complete(Unit)

        assertEquals("done", first.await()?.getOrNull())
        assertNull(second)
        assertEquals(1, runs)
        assertFalse(gate.busy)
    }

    @Test
    fun `a test run that throws reports the failure and frees the button`() = runBlocking {
        val gate = OneAtATime()
        val result = gate.run { error("workflow not found") }

        assertTrue(result!!.isFailure)
        assertFalse(gate.busy)
        assertEquals("ok", gate.run { "ok" }?.getOrNull())
    }
}
