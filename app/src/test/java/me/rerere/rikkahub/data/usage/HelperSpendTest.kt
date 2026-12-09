package me.rerere.rikkahub.data.usage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Helper calls tagged with a chat used to reach only the background ledger, never the room's daily spend. */
class HelperSpendTest {

    private val priced = Model(modelId = "fast", pricePromptPerToken = 1e-6, priceCompletionPerToken = 2e-6, priceCachedPromptPerToken = 1e-7)

    @Test
    fun `a priced helper call costs its tokens at the model's prices`() {
        val cost = helperCostOf(priced, TokenUsage(promptTokens = 1_000, completionTokens = 100, cachedTokens = 400))!!
        // 600 uncached x 1e-6 + 400 cached x 1e-7 + 100 out x 2e-6
        assertEquals(0.0006 + 0.00004 + 0.0002, cost.usd!!, 1e-12)
        assertEquals("uncached input plus output", 700L, cost.tokens)
    }

    @Test
    fun `an unpriced model still counts its tokens, and a provider's own figure wins`() {
        val unpriced = helperCostOf(Model(modelId = "local"), TokenUsage(promptTokens = 300, completionTokens = 50))!!
        assertNull(unpriced.usd)
        assertEquals(350L, unpriced.tokens)
        val reported = helperCostOf(Model(modelId = "router"), TokenUsage(promptTokens = 10, completionTokens = 10, cost = 0.003))!!
        assertEquals(0.003, reported.usd!!, 1e-12)
        assertNull("no usage, nothing to count", helperCostOf(priced, null))
    }

    @Test
    fun `a call tagged with a chat reaches the sink once, an untagged one never`() = runBlocking {
        val booked = mutableListOf<Triple<String, String, HelperCost>>()
        val sink = HelperSpendSink { id, source, cost -> booked += Triple(id, source, cost) }
        val provider = FakeProvider { TokenUsage(promptTokens = 1_000, completionTokens = 100) }

        provider.call("room_pick", "conv-1", sink)
        provider.call("journal", null, sink)

        assertEquals(1, booked.size)
        val (id, source, cost) = booked.single()
        assertEquals("conv-1", id)
        assertEquals("room_pick", source)
        assertEquals(0.0012, cost.usd!!, 1e-12)
        assertEquals(1_100L, cost.tokens)
    }

    @Test
    fun `a call cut by its timeout books the prompt it sent`() = runBlocking {
        val booked = mutableListOf<HelperCost>()
        val sink = HelperSpendSink { _, _, cost -> booked += cost }
        val provider = FakeProvider { throw CancellationException("timed out") }
        var cancelled = false
        try {
            provider.call("room_standing", "conv-2", sink, prompt = "x".repeat(4_000))
        } catch (e: CancellationException) {
            cancelled = true
        }
        assertTrue("the cancellation still reaches the caller", cancelled)
        assertEquals(1_000L, booked.single().tokens)
    }

    @Test
    fun `a helper call on the phone books the engine's tokens and never a price`() = runBlocking {
        val heldBefore = me.rerere.rikkahub.data.ai.OnDeviceChats.held
        me.rerere.rikkahub.data.ai.OnDeviceChats.held = { false }
        try {
            val booked = mutableListOf<HelperCost>()
            val onPhone = OnPhoneProvider(TokenUsage(promptTokens = 2_000, completionTokens = 100, cachedTokens = 1_500))
            onPhone.generateBackgroundText(
                source = "room_pick",
                conversationId = "conv-4",
                providerSetting = ProviderSetting.LlamaCppLocal(),
                messages = listOf(UIMessage.user("pick who answers")),
                // A price listed for the model (typed in by hand, say) still costs nothing per token on the phone.
                params = TextGenerationParams(model = priced),
                ledger = null,
                helperSpend = HelperSpendSink { _, _, cost -> booked += cost },
            )
            val cost = booked.single()
            assertNull("unpriced: ${cost.usd}", cost.usd)
            assertEquals("uncached input plus output", 600L, cost.tokens)
        } finally {
            me.rerere.rikkahub.data.ai.OnDeviceChats.held = heldBefore
        }
    }

    @Test
    fun `booking leaves the call's result as it was`() = runBlocking {
        val provider = FakeProvider { TokenUsage(promptTokens = 5, completionTokens = 5) }
        val result = provider.call("title", "conv-3", HelperSpendSink { _, _, _ -> })
        assertEquals("ok", result.message.toText())
        assertEquals(5, result.usage!!.promptTokens)
    }

    private suspend fun FakeProvider.call(
        source: String,
        conversationId: String?,
        sink: HelperSpendSink,
        prompt: String = "pick who answers",
    ): TextGenerationResult = generateBackgroundText(
        source = source,
        conversationId = conversationId,
        providerSetting = ProviderSetting.OpenAI(),
        messages = listOf(UIMessage.user(prompt)),
        params = TextGenerationParams(model = priced),
        ledger = null,
        helperSpend = sink,
    )

    /** A model on the phone whose engine reports [usage] for a helper call. */
    private class OnPhoneProvider(private val usage: TokenUsage) : Provider<ProviderSetting.LlamaCppLocal> {
        override suspend fun listModels(providerSetting: ProviderSetting.LlamaCppLocal) = emptyList<Model>()
        override suspend fun generateText(
            providerSetting: ProviderSetting.LlamaCppLocal,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ) = TextGenerationResult(
            id = "r",
            model = params.model.modelId,
            message = UIMessage.assistant("Mira"),
            usage = usage,
        )
        override suspend fun streamText(
            providerSetting: ProviderSetting.LlamaCppLocal,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ) = kotlinx.coroutines.flow.emptyFlow<me.rerere.ai.ui.StreamChunk>()
        override suspend fun generateImage(
            providerSetting: ProviderSetting,
            params: me.rerere.ai.provider.ImageGenerationParams,
        ) = kotlinx.coroutines.flow.emptyFlow<me.rerere.ai.ui.ImageGenerationItem>()
    }

    private class FakeProvider(private val usage: () -> TokenUsage) : Provider<ProviderSetting.OpenAI> {
        override suspend fun listModels(providerSetting: ProviderSetting.OpenAI) = emptyList<Model>()
        override suspend fun generateText(
            providerSetting: ProviderSetting.OpenAI,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ) = TextGenerationResult(
            id = "r",
            model = params.model.modelId,
            message = UIMessage.assistant("ok"),
            usage = usage(),
        )
        override suspend fun streamText(
            providerSetting: ProviderSetting.OpenAI,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ) = kotlinx.coroutines.flow.emptyFlow<me.rerere.ai.ui.StreamChunk>()
        override suspend fun generateImage(
            providerSetting: ProviderSetting,
            params: me.rerere.ai.provider.ImageGenerationParams,
        ) = kotlinx.coroutines.flow.emptyFlow<me.rerere.ai.ui.ImageGenerationItem>()
    }
}
