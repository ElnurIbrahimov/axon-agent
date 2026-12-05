package me.rerere.rikkahub.data.ai

import android.app.Application
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Continue writes the rest into the same reply instead of posting a "Continue." message. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ContinueReplyTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val question = UIMessage.user("tell me a story")
    private val partial = UIMessage.assistant("Once upon a ti")

    private fun texts(message: UIMessage) = message.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }

    @Test
    fun `the model gets the partial reply and a continue request only the wire sees`() = runBlocking {
        val harness = GenerationLoopHarness(context, listOf(GenerationLoopHarness.text("me, there was a fox.")))
        val messages = harness.run(listOf(question, partial), emptyList(), continueReply = true)

        val sent = harness.provider.requests.single().filter { it.role != MessageRole.SYSTEM }
        assertEquals(MessageRole.ASSISTANT, sent[sent.lastIndex - 1].role)
        assertEquals("Once upon a ti", sent[sent.lastIndex - 1].toText())
        assertEquals(MessageRole.USER, sent.last().role)
        assertTrue(sent.last().toText().contains("Continue", ignoreCase = true))
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT), messages.map { it.role })
    }

    @Test
    fun `the rest joins the same text of the same reply`() = runBlocking {
        val harness = GenerationLoopHarness(context, listOf(GenerationLoopHarness.text("me, there was a fox.")))
        val messages = harness.run(listOf(question, partial), emptyList(), continueReply = true)
        assertEquals(partial.id, messages.last().id)
        assertEquals(listOf("Once upon a time, there was a fox."), texts(messages.last()))
    }

    @Test
    fun `a streamed rest joins the same text too`() = runBlocking {
        val harness = GenerationLoopHarness(context, listOf(GenerationLoopHarness.text("me, there was a fox.")), stream = true)
        val messages = harness.run(listOf(question, partial), emptyList(), continueReply = true)
        assertEquals(listOf("Once upon a time, there was a fox."), texts(messages.last()))
    }

    @Test
    fun `the partial reply's thinking is not sent back`() = runBlocking {
        val thinking = partial.copy(parts = listOf(UIMessagePart.Reasoning("let me think")) + partial.parts)
        val harness = GenerationLoopHarness(context, listOf(GenerationLoopHarness.text("me.")))
        harness.run(listOf(question, thinking), emptyList(), continueReply = true)
        val sentReply = harness.provider.requests.single().last { it.role == MessageRole.ASSISTANT }
        assertTrue(sentReply.parts.none { it is UIMessagePart.Reasoning })
    }
}
