package me.rerere.rikkahub.data.ai.cost

import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/** The chat header shows what the conversation has cost, priced per message's own model. */
class ConversationCostTest {

    private val cheap = Model(id = Uuid.random(), modelId = "cheap", pricePromptPerToken = 1e-6, priceCompletionPerToken = 2e-6)

    private fun reply(model: Model?, usage: TokenUsage?) =
        UIMessage(role = MessageRole.ASSISTANT, parts = emptyList(), modelId = model?.id, usage = usage)

    @Test
    fun `replies are priced with their own model and add up`() {
        val messages = listOf(
            UIMessage(role = MessageRole.USER, parts = emptyList()),
            reply(cheap, TokenUsage(promptTokens = 1_000, completionTokens = 500)),
            reply(cheap, TokenUsage(promptTokens = 2_000, completionTokens = 0)),
        )
        val cost = conversationCost(messages) { id -> cheap.takeIf { it.id == id } }!!
        assertEquals(1_000e-6 + 500 * 2e-6 + 2_000e-6, cost.usd, 1e-12)
        assertFalse(cost.estimated)
    }

    @Test
    fun `a provider-reported cost wins and nothing priceable gives null`() {
        val reported = reply(null, TokenUsage(promptTokens = 10, completionTokens = 10, cost = 0.05))
        assertEquals(0.05, conversationCost(listOf(reported)) { null }!!.usd, 1e-12)
        assertNull(conversationCost(listOf(reply(null, TokenUsage(promptTokens = 10)))) { null })
        assertTrue(conversationCost(emptyList()) { null } == null)
    }

    @Test
    fun `a reply that can no longer be priced makes the total an estimate`() {
        val priced = reply(cheap, TokenUsage(promptTokens = 1_000))
        val orphan = reply(null, TokenUsage(promptTokens = 1_000))
        val cost = conversationCost(listOf(priced, orphan)) { id -> cheap.takeIf { it.id == id } }!!
        assertTrue(cost.estimated)
    }
}
