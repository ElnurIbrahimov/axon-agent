package me.rerere.rikkahub.data.usage

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.OnDeviceChats
import me.rerere.rikkahub.data.ai.OnDeviceModelBusyException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every helper call goes through generateBackgroundText. One to a model on the phone while that
 * engine holds a chat (one generating, or one whose prompt it keeps for the next turn) would push
 * the chat out, or load another model over it: it is refused before it reaches the engine, as an
 * IllegalStateException its callers already treat as a failed helper call.
 */
class OnDeviceHelperBusyTest {

    private val heldBefore = OnDeviceChats.held

    @After
    fun tearDown() {
        OnDeviceChats.held = heldBefore
    }

    @Test
    fun `a helper call is refused while the engine it needs holds a chat`() = runBlocking {
        OnDeviceChats.held = { it is ProviderSetting.LlamaCppLocal }
        val engine = CountingProvider<ProviderSetting.LlamaCppLocal>()

        val failure = refusalOf { engine.title(ProviderSetting.LlamaCppLocal(enabled = true)) }

        assertTrue("refused: $failure", failure is OnDeviceModelBusyException)
        assertTrue("a failed helper call to its callers", failure is IllegalStateException)
        assertTrue("it names the call: ${failure?.message}", failure?.message.orEmpty().contains("title"))
        assertEquals("nothing reached the engine", 0, engine.calls.get())
    }

    @Test
    fun `the same call runs once the engine holds no chat`() = runBlocking {
        OnDeviceChats.held = { false }
        val engine = CountingProvider<ProviderSetting.LlamaCppLocal>()

        val result = engine.title(ProviderSetting.LlamaCppLocal(enabled = true))

        assertEquals("Tide tables", result.message.toText())
        assertEquals(1, engine.calls.get())
    }

    @Test
    fun `a call the owner started runs even while the engine holds a chat`() = runBlocking {
        OnDeviceChats.held = { true }
        val engine = CountingProvider<ProviderSetting.LlamaCppLocal>()

        val result = engine.generateBackgroundText(
            source = "artifact_edit",
            providerSetting = ProviderSetting.LlamaCppLocal(enabled = true),
            messages = listOf(UIMessage.user("Shorten the second paragraph")),
            params = TextGenerationParams(model = Model(modelId = "chat-model")),
            ledger = null,
            helperSpend = null,
            userStarted = true,
        )

        assertEquals("Tide tables", result.message.toText())
        assertEquals(1, engine.calls.get())
    }

    @Test
    fun `each engine answers for itself, and a cloud call is never held up`() = runBlocking {
        // LiteRT holds a chat; llama.cpp does not.
        OnDeviceChats.held = { it is ProviderSetting.LiteRtLocal }
        val liteRt = CountingProvider<ProviderSetting.LiteRtLocal>()
        val llamaCpp = CountingProvider<ProviderSetting.LlamaCppLocal>()

        assertTrue(refusalOf { liteRt.title(ProviderSetting.LiteRtLocal(enabled = true)) } is OnDeviceModelBusyException)
        assertEquals(0, liteRt.calls.get())
        llamaCpp.title(ProviderSetting.LlamaCppLocal(enabled = true))
        assertEquals(1, llamaCpp.calls.get())

        // Even with every engine busy, a call to a cloud model goes out.
        OnDeviceChats.held = { true }
        val cloud = CountingProvider<ProviderSetting.OpenAI>()
        cloud.title(ProviderSetting.OpenAI())
        assertEquals(1, cloud.calls.get())
    }

    private suspend fun refusalOf(call: suspend () -> Unit): Throwable? = try {
        call()
        null
    } catch (e: OnDeviceModelBusyException) {
        e
    }

    private suspend fun <T : ProviderSetting> CountingProvider<T>.title(setting: T): TextGenerationResult =
        generateBackgroundText(
            source = "title",
            conversationId = "chat-1",
            providerSetting = setting,
            messages = listOf(UIMessage.user("When does the tide turn at Brightwater?")),
            params = TextGenerationParams(model = Model(modelId = "helper-model")),
            ledger = null,
            helperSpend = null,
        )

    private class CountingProvider<T : ProviderSetting> : Provider<T> {
        val calls = AtomicInteger()

        override suspend fun listModels(providerSetting: T) = emptyList<Model>()

        override suspend fun generateText(
            providerSetting: T,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult {
            calls.incrementAndGet()
            return TextGenerationResult(
                id = "r",
                model = params.model.modelId,
                message = UIMessage.assistant("Tide tables"),
            )
        }

        override suspend fun streamText(
            providerSetting: T,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<StreamChunk> = emptyFlow()

        override suspend fun generateImage(
            providerSetting: ProviderSetting,
            params: ImageGenerationParams,
        ): Flow<ImageGenerationItem> = emptyFlow()
    }
}
