package me.rerere.rikkahub.ui.components.ai

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.MessageQueueState
import me.rerere.rikkahub.service.QueuedMessage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The queue panel's line: kept messages from before the app closed wait for Resume in a queue
 * that is not paused, so the line says they wait and counts them, and does not say "paused".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MessageQueuePanelTest {

    @get:Rule
    val compose = createComposeRule()

    private fun message(text: String, restored: Boolean = false) =
        QueuedMessage(parts = listOf(UIMessagePart.Text(text)), restored = restored)

    private fun show(state: MessageQueueState) {
        compose.setContent {
            MaterialTheme {
                MessageQueuePanel(state = state, onRemove = {}, onBeginEdit = { null }, onFinishEdit = { _, _ -> }, onResume = {})
            }
        }
    }

    @Test
    fun `kept messages in a running queue are counted as waiting, not as a paused queue`() {
        show(MessageQueueState(messages = listOf(message("a", restored = true), message("b", restored = true), message("new"))))

        compose.onNodeWithText("2 messages you queued before Axon closed are waiting — Resume sends them").assertExists()
        compose.onAllNodesWithText("Queue paused · 3").assertCountEquals(0)
        compose.onNodeWithText("Resume sending").assertExists()
    }

    @Test
    fun `a helper's result waiting in the queue is named, and can be removed but not edited`() {
        val result = QueuedMessage(parts = listOf(UIMessagePart.SubAgentResult(runId = "r1", label = "flights", status = "SUCCEEDED")))
        show(MessageQueueState(messages = listOf(result, message("new"))))

        compose.onNodeWithText("1. Helper's result: flights").assertExists()
        compose.onAllNodesWithText("Edit").assertCountEquals(1)
        compose.onAllNodesWithText("Remove").assertCountEquals(2)
    }

    @Test
    fun `a paused queue still says paused and counts everything`() {
        show(MessageQueueState(messages = listOf(message("a", restored = true), message("new")), paused = true))

        compose.onNodeWithText("Queue paused · 2").assertExists()
        compose.onNodeWithText("Resume sending").assertExists()
    }
}
