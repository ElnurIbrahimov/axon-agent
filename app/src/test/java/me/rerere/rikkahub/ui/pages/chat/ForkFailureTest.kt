package me.rerere.rikkahub.ui.pages.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.Conversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.uuid.Uuid

// Robolectric for android.util.Log in the code under test.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ForkFailureTest {

    @Test
    fun `a fork that fails comes back as a failure instead of crashing the app`() = runBlocking {
        val result = forkOrFailure { throw IllegalStateException("message not found") }

        assertTrue(result.isFailure)
        assertEquals("message not found", result.exceptionOrNull()?.message)
    }

    @Test
    fun `a fork that works comes back with the new chat`() = runBlocking {
        val fork = Conversation.ofId(Uuid.random())

        assertEquals(fork, forkOrFailure { fork }.getOrNull())
    }

    @Test(expected = CancellationException::class)
    fun `leaving the chat while forking still cancels`(): Unit = runBlocking {
        forkOrFailure { throw CancellationException("left") }
    }
}
