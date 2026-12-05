package me.rerere.rikkahub.ui.components.ai

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import me.rerere.rikkahub.service.shouldResumeQueueOnSend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Typing while a reply is written: Stop stops it, a separate arrow queues the text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SendWhileStreamingTest {

    @get:Rule
    val compose = createComposeRule()

    private val seen = mutableListOf<String>()

    private fun show(loading: Boolean, empty: Boolean) {
        compose.setContent {
            MaterialTheme {
                ComposerSendControls(
                    loading = loading,
                    empty = empty,
                    onPrimary = { seen += "primary" },
                    onQueue = { seen += "queue" },
                    onLongClick = {},
                )
            }
        }
    }

    @Test
    fun `with text during a reply there is a stop and a queue arrow`() {
        show(loading = true, empty = false)
        compose.onNodeWithContentDescription("Send after this reply").performClick()
        compose.onNodeWithContentDescription("Stop").performClick()
        assertEquals(listOf("queue", "primary"), seen)
    }

    @Test
    fun `with nothing typed during a reply there is only stop`() {
        show(loading = true, empty = true)
        compose.onAllNodesWithContentDescription("Send after this reply").assertCountEquals(0)
    }

    @Test
    fun `outside a reply there is only send`() {
        show(loading = false, empty = false)
        compose.onAllNodesWithContentDescription("Send after this reply").assertCountEquals(0)
        compose.onNodeWithContentDescription("Send").performClick()
        assertEquals(listOf("primary"), seen)
    }

    @Test
    fun `a message the user sends resumes a paused queue`() {
        assertTrue(shouldResumeQueueOnSend(queueEmpty = false, appOrigin = null))
        assertTrue(shouldResumeQueueOnSend(queueEmpty = true, appOrigin = "cron"))
        assertFalse(shouldResumeQueueOnSend(queueEmpty = false, appOrigin = "cron"))
        assertFalse("a helper's result never sends what his Stop held", shouldResumeQueueOnSend(queueEmpty = false, appOrigin = null, workerResult = true))
        assertTrue(shouldResumeQueueOnSend(queueEmpty = true, appOrigin = null, workerResult = true))
    }
}
