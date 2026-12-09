package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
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
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.OnDeviceChats
import me.rerere.rikkahub.data.ai.limits.ToolRuntimeLimits
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.scriptedChunks
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The real engine with a chat on a model on the phone (a llama.cpp stand-in under its registered
 * name). No helper call reaches that engine: the planning pass and the reflection skip it, a
 * summary of the chat needs a compression model he picked off the phone, and a helper he did put
 * on the phone is refused while the engine holds a chat (the chat goes on without it).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OnDeviceHelperRoutingScenarioTest {

    private var rig: ChatEngineRig? = null
    private val heldBefore = OnDeviceChats.held
    private val stepsBefore = ToolRuntimeLimits.maxToolSteps
    private val local = Model(modelId = "local-3b.gguf", displayName = "Local 3B", abilities = listOf(ModelAbility.TOOL))

    @After
    fun tearDown() {
        OnDeviceChats.held = heldBefore
        ToolRuntimeLimits.maxToolSteps = stepsBefore
        rig?.close()
    }

    @Test
    fun `a chat on the phone gets no planning call`() {
        OnDeviceChats.held = { false }
        val engine = LocalEngine(UIMessage.assistant("Here is a plan for your week."))
        val rig = onDeviceRig(engine) { it.copy(enablePlanningPass = true) }
        val id = rig.newChat()

        // Long enough to count as a task: the planning pass used to ask the chat's own model first.
        rig.send(id, "please look through my notes and draft a plan for the whole week ahead of me")
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText()?.endsWith("for your week.") == true }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("only the chat request reached the engine: ${engine.calls}", listOf(true), engine.calls.toList())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a forced stop on the phone gets no reflection call, only its wrap-up`() {
        OnDeviceChats.held = { false }
        ToolRuntimeLimits.maxToolSteps = 1
        // A read-only tool the approval policy runs unasked.
        val lookup = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = { listOf(UIMessagePart.Text("""{"time":"12:00"}""")) },
        )
        val engine = LocalEngine(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Tool(toolCallId = "call-1", toolName = "get_time_info", input = "{}")),
            ),
            UIMessage.assistant("Done: read the time. Left: the rest."),
        )
        val rig = onDeviceRig(engine, tools = listOf(lookup))
        val id = rig.newChat()

        rig.send(id, "find it")
        rig.awaitIdle(id, timeoutMs = 10_000)

        val last = rig.persisted(id)!!.currentMessages.last()
        assertEquals("the reply: ${last.parts}", "max_steps", last.stopReason)
        assertEquals(
            "the tool step and the wrap-up, no reflection on the engine: ${engine.calls}",
            listOf(true, true),
            engine.calls.toList(),
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a chat on the phone is not summarised by its own model`() {
        OnDeviceChats.held = { false }
        val engine = LocalEngine()
        val rig = onDeviceRig(engine)
        val history = (1..4).flatMap { i -> listOf(UIMessage.user("question $i"), UIMessage.assistant("answer $i")) }
        val id = rig.newChat(history)

        // No compression model picked (Auto): the chat's own model used to write the summary.
        val result = rig.drive {
            rig.service.compressConversation(
                conversationId = id,
                conversation = rig.service.getConversationFlow(id).value,
                additionalPrompt = "",
                targetTokens = 400,
                keepRecentMessages = 2,
            )
        }

        assertTrue("refused: $result", result.isFailure)
        assertEquals(
            rig.app.getString(R.string.chat_page_compress_on_device_needs_model),
            result.exceptionOrNull()?.message,
        )
        assertTrue("the engine was never asked: ${engine.calls}", engine.calls.isEmpty())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a helper put on the phone is refused while its engine holds a chat, and the chat goes on`() {
        // The llama.cpp engine keeps a chat's prompt (another chat on it, say).
        OnDeviceChats.held = { it is ProviderSetting.LlamaCppLocal }
        val engine = LocalEngine()
        // The chat runs in the cloud (the rig's model); the fast model he picked is on the phone.
        val rig = ChatEngineRig { s ->
            s.copy(
                providers = s.providers + ProviderSetting.LlamaCppLocal(enabled = true, models = listOf(local)),
                fastModelId = local.id,
            )
        }.also { built ->
            rig = built
            built.koin.get<ProviderManager>().registerProvider("local_llamacpp", engine)
        }
        rig.provider.script(MODEL_ID, reply("The tide turns at six."))
        val id = rig.newChat()

        rig.send(id, "when does the tide turn")
        rig.awaitIdle(id, timeoutMs = 10_000)
        // The title is a fast-model helper: refused, it falls back to his own words.
        val titled = rig.awaitState(id, timeoutMs = 10_000) { it.title.isNotBlank() }

        assertEquals("when does the tide turn", titled.title)
        assertTrue(titled.currentMessages.last().toText().endsWith("The tide turns at six."))
        assertTrue("no helper reached the engine: ${engine.calls}", engine.calls.isEmpty())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    /** A rig whose chat runs on [local], answered by [engine] under llama.cpp's registered name. */
    private fun onDeviceRig(
        engine: LocalEngine,
        tools: List<Tool> = emptyList(),
        configure: (Settings) -> Settings = { it },
    ): ChatEngineRig = ChatEngineRig(tools) { s ->
        configure(
            s.copy(
                // The rig's own provider stays in the list: the rig waits for it to be saved.
                providers = s.providers + ProviderSetting.LlamaCppLocal(enabled = true, models = listOf(local)),
                chatModelId = local.id,
            ),
        )
    }.also { built ->
        rig = built
        built.koin.get<ProviderManager>().registerProvider("local_llamacpp", engine)
    }

    /** llama.cpp's stand-in: streams [replies] in order and records each call (true: a chat request). */
    private class LocalEngine(vararg replies: UIMessage) : Provider<ProviderSetting.LlamaCppLocal> {
        private val queue = ArrayDeque(replies.toList())

        /** One entry per call: true for a streamed chat request, false for a helper call. */
        val calls = CopyOnWriteArrayList<Boolean>()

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
