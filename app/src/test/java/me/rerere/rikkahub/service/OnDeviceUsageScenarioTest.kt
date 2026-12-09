package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.OnDeviceChats
import me.rerere.rikkahub.data.ai.local.LocalSpeed
import me.rerere.rikkahub.data.ai.local.OnDeviceFacts
import me.rerere.rikkahub.data.datastore.AutoCompactionThresholdMode
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.scriptedChunks
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The real engine with a chat on a model on the phone whose engine now reports its usage. That
 * usage fills the reply's numbers (what the context meter reads), but it never starts a
 * compaction with the local model: a chat on the phone is summarised only by a compression model
 * he picked off the phone, and without one its request is never swapped for the stored view.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OnDeviceUsageScenarioTest {

    private var rig: ChatEngineRig? = null
    private val heldBefore = OnDeviceChats.held
    private val contextBefore = OnDeviceFacts.contextTokens
    private val speedBefore = OnDeviceFacts.speed
    private val local = Model(modelId = "local-3b.gguf", displayName = "Local 3B", abilities = listOf(ModelAbility.TOOL))

    @After
    fun tearDown() {
        OnDeviceChats.held = heldBefore
        OnDeviceFacts.contextTokens = contextBefore
        OnDeviceFacts.speed = speedBefore
        OnDeviceFacts.clearContexts()
        rig?.close()
    }

    @Test
    fun `the engine's usage past the trigger never compacts a chat on the phone`() {
        OnDeviceChats.held = { false }
        OnDeviceFacts.contextTokens = { _, _, _ -> 4_096 }
        OnDeviceFacts.speed = { _, _ -> LocalSpeed(sample = null, onGpu = false) }
        // A read-only tool the approval policy runs unasked, with a long result.
        val lookup = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = { listOf(UIMessagePart.Text("Noon. " + "Lots of detail about the time zone. ".repeat(170))) },
        )
        val engine = LocalEngine(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Tool(toolCallId = "call-1", toolName = "get_time_info", input = "{}")),
                usage = TokenUsage(promptTokens = 4_500, completionTokens = 20),
            ),
            UIMessage.assistant("It is noon.").copy(usage = TokenUsage(promptTokens = 6_200, completionTokens = 12)),
        )
        val rig = ChatEngineRig(listOf(lookup)) { s ->
            s.copy(
                // The rig's own provider stays in the list: the rig waits for it to be saved.
                providers = s.providers + ProviderSetting.LlamaCppLocal(enabled = true, models = listOf(local)),
                chatModelId = local.id,
                enableAutoCompaction = true,
                // A trigger of 1K tokens: far below what the engine reports after the tool step.
                autoCompactionThresholdMode = AutoCompactionThresholdMode.TOKENS,
                autoCompactionThresholdTokensK = 1,
            )
        }.also { built ->
            rig = built
            built.koin.get<ProviderManager>().registerProvider("local_llamacpp", engine)
        }
        val id = rig.newChat()

        rig.send(id, "what time is it")
        rig.awaitIdle(id, timeoutMs = 10_000)

        val reply = rig.persisted(id)!!.currentMessages.last()
        assertTrue("the answer: ${reply.toText()}", reply.toText().trim().endsWith("It is noon."))
        assertEquals("the tool step and the answer, no summary call: ${engine.calls}", listOf(true, true), engine.calls.toList())
        assertTrue("the reply carries the engine's usage: ${reply.usage}", (reply.usage?.promptTokens ?: 0) > 0)
        assertTrue(
            "the answer's request was not swapped for a compacted view: ${reply.stepUsages}",
            reply.stepUsages.none { it.miss == "compaction" },
        )
        assertTrue(
            "the answer's request still carries the whole chat: ${engine.requests.last().map { it.role }}",
            engine.requests.last().any { message -> message.role == MessageRole.USER && message.toText().contains("what time is it") },
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    /** llama.cpp's stand-in: streams [replies] in order and records each call (true: a chat request). */
    private class LocalEngine(vararg replies: UIMessage) : Provider<ProviderSetting.LlamaCppLocal> {
        private val queue = ArrayDeque(replies.toList())

        /** One entry per call: true for a streamed chat request, false for a helper call. */
        val calls = CopyOnWriteArrayList<Boolean>()

        /** What each chat request carried. */
        val requests = CopyOnWriteArrayList<List<UIMessage>>()

        override suspend fun listModels(providerSetting: ProviderSetting.LlamaCppLocal) = providerSetting.models

        override suspend fun generateText(
            providerSetting: ProviderSetting.LlamaCppLocal,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult {
            calls += false
            return TextGenerationResult(
                id = "local-helper-${calls.size}",
                model = params.model.modelId,
                message = UIMessage.assistant("A summary of the chat."),
                finishReason = "stop",
            )
        }

        override suspend fun streamText(
            providerSetting: ProviderSetting.LlamaCppLocal,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<StreamChunk> {
            calls += true
            requests += messages
            val reply = synchronized(queue) { queue.removeFirstOrNull() } ?: UIMessage.assistant("No more scripted replies.")
            val chunks = scriptedChunks(reply, "local-reply-${calls.size}")
            return flow { chunks.forEach { emit(it) } }
        }

        override suspend fun generateImage(
            providerSetting: ProviderSetting,
            params: ImageGenerationParams,
        ): Flow<ImageGenerationItem> = error("an on-device model makes no images")
    }
}
