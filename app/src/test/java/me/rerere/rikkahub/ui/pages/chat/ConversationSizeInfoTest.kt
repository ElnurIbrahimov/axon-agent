package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import me.rerere.rikkahub.R
import kotlin.uuid.Uuid

/**
 * 2026-10-22 ten-lens L07-P10 - the size warning was memoised on `nodeCount + lastId`, but the
 * assistant's token usage is written onto the SAME node after the turn completes. Neither key
 * moved, so the warning could not fire for the turn that crossed the threshold - only one turn
 * later, when a new node changed the count. The token figure is part of the key now.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ConversationSizeInfoTest {

    private fun assistant(promptTokens: Int) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = emptyList(),
        usage = TokenUsage(promptTokens = promptTokens, completionTokens = 1, totalTokens = promptTokens + 1),
    )

    private fun conversation(vararg nodes: MessageNode) =
        Conversation(assistantId = Uuid.random(), messageNodes = nodes.toList())

    @Test
    fun `the newest assistant turn carries the figure`() {
        val conversation = conversation(
            MessageNode(messages = listOf(UIMessage.user("hi"))),
            MessageNode(messages = listOf(assistant(1_000))),
            MessageNode(messages = listOf(UIMessage.user("again"))),
            MessageNode(messages = listOf(assistant(250_000))),
        )
        assertEquals(250_000, lastAssistantInputTokens(conversation))
    }

    @Test
    fun `usage arriving on the same node flips the warning`() {
        // Same node count, same ids - only the usage changes, which is exactly the streamed turn.
        val before = conversation(
            MessageNode(messages = listOf(UIMessage.user("hi"))),
            MessageNode(messages = listOf(assistant(0))),
        )
        val after = conversation(
            MessageNode(messages = listOf(UIMessage.user("hi"))),
            MessageNode(messages = listOf(assistant(180_000))),
        )

        assertFalse(conversationSizeInfo(before, contextWindow = 200_000).showWarning)
        assertTrue(
            "a turn at 90% of the window must warn on the turn that produced it",
            conversationSizeInfo(after, contextWindow = 200_000).showWarning,
        )
        assertEquals(0, lastAssistantInputTokens(before))
        assertEquals(180_000, lastAssistantInputTokens(after))
    }

    @Test
    fun `an unknown window falls back to the legacy absolute threshold`() {
        val conversation = conversation(MessageNode(messages = listOf(assistant(310_000))))
        assertTrue(conversationSizeInfo(conversation, contextWindow = null).exceedInputTokenThreshold)
        val small = conversation(MessageNode(messages = listOf(assistant(1_000))))
        assertFalse(conversationSizeInfo(small, contextWindow = null).exceedInputTokenThreshold)
    }

    @Test
    fun `a multi-step turn reports its last request, not the summed prompts`() {
        val turn = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            usage = TokenUsage(promptTokens = 450_000, totalTokens = 451_000, lastRequestPromptTokens = 160_000),
        )
        val conversation = conversation(
            MessageNode(messages = listOf(UIMessage.user("research this"))),
            MessageNode(messages = listOf(turn)),
        )

        assertEquals(160_000, lastAssistantInputTokens(conversation))
        assertFalse(conversationSizeInfo(conversation, contextWindow = 200_000).showWarning)
    }

    @Test
    fun `usage without a last-request figure falls back to the prompt tokens`() {
        val conversation = conversation(MessageNode(messages = listOf(assistant(42_000))))
        assertEquals(42_000, lastAssistantInputTokens(conversation))
    }

    @Test
    fun `a conversation without an assistant turn reports zero`() {
        val conversation = conversation(MessageNode(messages = listOf(UIMessage.user("hi"))))
        assertEquals(0, lastAssistantInputTokens(conversation))
        assertFalse(conversationSizeInfo(conversation, contextWindow = 200_000).showWarning)
    }

    @Test
    fun `the dialog says tokens when the context fired it, and the message count otherwise`() {
        // It always said "Current message count: N", even when a 180k-token reply fired it.
        val byTokens = conversation(
            MessageNode(messages = listOf(UIMessage.user("hi"))),
            MessageNode(messages = listOf(assistant(180_000))),
        )
        assertTrue(sizeWarningIsTokens(conversationSizeInfo(byTokens, contextWindow = 200_000)))

        val byCount = conversation(
            *Array(MESSAGE_NODE_WARNING_THRESHOLD + 1) { MessageNode(messages = listOf(UIMessage.user("n$it"))) },
        )
        val countInfo = conversationSizeInfo(byCount, contextWindow = 200_000)
        assertTrue(countInfo.showWarning)
        assertFalse(sizeWarningIsTokens(countInfo))

        val both = conversation(
            *Array(MESSAGE_NODE_WARNING_THRESHOLD + 1) { MessageNode(messages = listOf(UIMessage.user("n$it"))) },
            MessageNode(messages = listOf(assistant(190_000))),
        )
        assertTrue("the context is what the model hits first", sizeWarningIsTokens(conversationSizeInfo(both, contextWindow = 200_000)))
    }

    /** The dialog's line in the app's current language, the number written that language's way. */
    private fun tokensLine(): String {
        val resources = RuntimeEnvironment.getApplication().resources
        val number = sizeWarningTokens(180_000, resources.configuration.locales[0])
        // A grouping space may be a no-break one.
        return resources.getString(R.string.chat_size_dialog_content_tokens, number).replace('\u00A0', ' ').replace('\u202F', ' ')
    }

    @Test
    @Config(qualifiers = "en")
    fun `the long-chat line says tokens in English`() {
        assertEquals(
            "The last reply used 180,000 tokens of context, close to what the model can take. Consider compressing this chat or starting a new one.",
            tokensLine(),
        )
    }

    @Test
    @Config(qualifiers = "zh")
    fun `the long-chat line says tokens in Chinese`() {
        assertEquals("上一条回复用了 180,000 tokens 的上下文，已接近模型能接收的上限。建议压缩此对话或新建对话。", tokensLine())
    }

    @Test
    @Config(qualifiers = "ru")
    fun `the long-chat line says tokens in Russian, with the number grouped by spaces`() {
        assertEquals("Контекст последнего ответа — 180 000 (в токенах), это почти предел модели. Сожмите этот чат или начните новый.", tokensLine())
    }
}
