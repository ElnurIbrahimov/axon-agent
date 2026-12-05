package me.rerere.rikkahub.ui.components.ai

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ImportPickedTest {

    @Test
    fun `picked files are copied off the main thread`() = runBlocking {
        val main = Thread.currentThread()
        val copier = importPicked { Thread.currentThread() }.getOrThrow()

        assertNotSame(main, copier)
    }

    @Test
    fun `a pick that cannot be read comes back as a failure instead of crashing`() = runBlocking {
        assertTrue(importPicked { throw SecurityException("no access") }.isFailure)
    }
}
