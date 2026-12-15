package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.cost.conversationCost
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * The chat header shows what the chat has cost. Providers that report usage on every chunk
 * (Gemini) re-priced the whole chat per chunk, on the main thread: every version of every
 * message, each with a model lookup. A change now prices only the message it touched.
 */
class ChatCostTallyTest {

    private val cheap = Model(id = Uuid.random(), modelId = "cheap", pricePromptPerToken = 1e-6, priceCompletionPerToken = 2e-6)

    private fun reply(tokens: Int, model: Model? = cheap) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text("answer")),
        modelId = model?.id,
        usage = TokenUsage(promptTokens = tokens, completionTokens = tokens / 2),
    )

    private fun chat(vararg messages: UIMessage) = messages.map { MessageNode(messages = listOf(it)) }

    @Test
    fun `a usage change on the streaming reply prices that reply alone`() {
        var lookups = 0
        val tally = ChatCostTally { id -> lookups++; cheap.takeIf { it.id == id } }
        val history = (1..300).map { reply(1_000 + it) }
        val streaming = reply(10)

        tally.price(chat(*history.toTypedArray(), streaming))
        assertEquals(301, tally.pricings)

        // Five chunks, each with fresh usage on the last message only.
        var current = streaming
        repeat(5) { chunk ->
            current = current.copy(usage = TokenUsage(promptTokens = 10, completionTokens = 20 + chunk))
            tally.price(chat(*history.toTypedArray(), current))
        }
        assertEquals(306, tally.pricings)
        assertEquals(306, lookups)
    }

    @Test
    fun `the total matches pricing the whole chat`() {
        val orphan = reply(1_000, model = null)
        val messages = listOf(reply(1_000), reply(2_500), orphan, UIMessage.user("hi"))
        val tally = ChatCostTally { id -> cheap.takeIf { it.id == id } }

        assertEquals(
            conversationCost(messages) { id -> cheap.takeIf { it.id == id } },
            tally.price(chat(*messages.toTypedArray())),
        )
        // A message removed (a deleted turn) leaves the total, and nothing is priced again.
        val before = tally.pricings
        assertEquals(
            conversationCost(messages.drop(1)) { id -> cheap.takeIf { it.id == id } },
            tally.price(chat(*messages.drop(1).toTypedArray())),
        )
        assertEquals(before, tally.pricings)
    }
}
