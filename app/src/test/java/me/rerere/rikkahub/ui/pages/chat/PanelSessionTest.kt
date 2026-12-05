package me.rerere.rikkahub.ui.pages.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class PanelSessionTest {

    @Test
    fun `closing the panel stops its models and the sheet does not come back`() = runBlocking {
        val state = MutableStateFlow<String?>(null)
        val stopped = CompletableDeferred<Unit>()
        coroutineScope {
            val session = PanelSession(this, state)
            session.start(loading = "asking", work = {
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }) { "answers" }
            yield()
            assertEquals("asking", state.value)

            session.dismiss()
            yield()

            assertTrue(stopped.isCompleted)
            assertNull(state.value)
            coroutineContext.cancelChildren()
        }
    }

    @Test
    fun `a panel that fails shows its failure instead of crashing`() = runBlocking {
        val state = MutableStateFlow<String?>(null)
        coroutineScope {
            PanelSession(this, state).start(loading = "asking", work = { error("network") }, failed = { "failed: ${it.message}" }) { "answers" }
        }
        assertEquals("failed: network", state.value)
    }
}
