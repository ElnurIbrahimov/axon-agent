package me.rerere.rikkahub.data.ai

import android.app.Application
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import me.rerere.ai.agent.ports.AgentLogSink
import me.rerere.ai.agent.ports.AgentMemory
import me.rerere.ai.agent.ports.AgentStrings
import me.rerere.ai.agent.ports.ConversationHistory
import me.rerere.ai.agent.ports.MemoryPromptBlock
import me.rerere.ai.agent.ports.MemorySnapshot
import me.rerere.ai.agent.ports.TurnTelemetry
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.testsupport.chat.scriptedChunks
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * A chat turn on a model on the phone, through the real generation loop on virtual time (the
 * loop runs on the test's scheduler, so its stream timeouts and retry waits take no real time).
 *
 *  - The engine sends a heartbeat every 15 s while it works without text (reading the prompt, a
 *    tool call held back until it is complete): three silent minutes do not end the turn.
 *  - An engine that sends nothing at all still times out.
 *  - A failed read is retried once, not the five times the settings allow a cloud model: each
 *    retry reads the whole prompt again.
 *  - A reply its length cap ended (Finish "length") runs none of its tool calls.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OnDeviceStreamTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val model = Model(modelId = "local-3b.gguf", displayName = "Local 3B", abilities = listOf(ModelAbility.TOOL))
    private val settings = Settings().copy(
        providers = listOf(ProviderSetting.LlamaCppLocal(enabled = true, models = listOf(model))),
    )
    private val assistant = Assistant(streamOutput = true, reasoningLevel = ReasoningLevel.OFF)

    @Test
    fun `heartbeats keep an on-device turn alive through three silent minutes`() = runTest {
        val engine = LocalEngine {
            emit(StreamChunk.TextStart("t"))
            emit(StreamChunk.TextDelta("t", "Reading your calendar."))
            // A tool call held back until complete: no text for three minutes, only heartbeats.
            repeat(12) {
                delay(15_000)
                emit(StreamChunk.Heartbeat)
            }
            emit(StreamChunk.TextDelta("t", " Nothing today."))
            emit(StreamChunk.TextEnd("t"))
            emit(StreamChunk.Finish(finishReason = "stop"))
        }

        val (messages, failure) = loopOn(engine).turn()

        assertNull("the turn ended: $failure", failure)
        assertEquals("Reading your calendar. Nothing today.", messages.last().toText())
        assertEquals("one read, no retry", 1, engine.reads.get())
        assertTrue("three minutes went by: ${testScheduler.currentTime} ms", testScheduler.currentTime >= 180_000)
    }

    @Test
    fun `heartbeats keep an on-device turn alive while it reads a long prompt`() = runTest {
        val engine = LocalEngine {
            // Loading the model and reading the chat: three minutes before the first word.
            repeat(12) {
                delay(15_000)
                emit(StreamChunk.Heartbeat)
            }
            emit(StreamChunk.TextStart("t"))
            emit(StreamChunk.TextDelta("t", "Nothing on your calendar today."))
            emit(StreamChunk.TextEnd("t"))
            emit(StreamChunk.Finish(finishReason = "stop"))
        }

        val (messages, failure) = loopOn(engine).turn()

        assertNull("the turn ended: $failure", failure)
        assertEquals("Nothing on your calendar today.", messages.last().toText())
        assertEquals("one read, no retry", 1, engine.reads.get())
    }

    @Test
    fun `an on-device engine that sends nothing still times out`() = runTest {
        val engine = LocalEngine { awaitCancellation() }

        val (_, failure) = loopOn(engine).turn()

        assertTrue(
            "the watchdog ended it: $failure",
            failure is IOException && failure.message.orEmpty().contains(STREAM_INACTIVITY_TIMEOUT_MESSAGE),
        )
        assertEquals("the first read and one retry", 2, engine.reads.get())
    }

    @Test
    fun `a failed read of an on-device turn is retried once, not five times`() = runTest {
        val engine = LocalEngine { throw IOException("llama.cpp: decode failed") }

        val (_, failure) = loopOn(engine).turn()

        assertTrue("the failure surfaced: $failure", failure is IOException)
        assertEquals(
            "the first read and one retry (the settings allow a cloud model five)",
            2,
            engine.reads.get(),
        )
        assertEquals(5, settings.responseStreamMaxRetries)
    }

    @Test
    fun `a local reply its length cap ended runs none of its tool calls`() = runTest {
        val calls = mutableListOf<String>()
        val cutOff = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool(toolCallId = "c1", toolName = "search_web", input = """{"query":"trains to"}""")),
            finishReason = "length",
        )
        val engine = LocalEngine { scriptedChunks(cutOff, "local-1").forEach { emit(it) } }

        val (messages, failure) = loopOn(engine).turn(
            tools = listOf(GenerationLoopHarness.recordingTool("search_web", calls = calls)),
        )

        assertNull("the turn ended: $failure", failure)
        assertTrue("a cut-off call never runs: $calls", calls.isEmpty())
        assertEquals("one read, nothing after it", 1, engine.reads.get())
        val call = messages.last().getTools().single()
        assertEquals(DenialSource.TRUNCATED, (call.approvalState as ToolApprovalState.Denied).source)
        assertEquals("truncated", messages.last().stopReason)
    }

    /** One turn of [this] loop; the conversation as it last emitted it, and the failure, if any. */
    private suspend fun GenerationLoop.turn(tools: List<Tool> = emptyList()): Pair<List<UIMessage>, Throwable?> {
        var last: List<UIMessage> = emptyList()
        val failure = runCatching {
            generateText(
                settings = settings,
                model = model,
                messages = listOf(UIMessage.user("what is on my calendar today")),
                assistant = assistant,
                tools = tools,
            ).collect { chunk -> if (chunk is GenerationChunk.Messages) last = chunk.messages }
        }.exceptionOrNull()
        return last to failure
    }

    /** The real loop with fake ports, its turns on this test's scheduler, [engine] as llama.cpp. */
    private fun TestScope.loopOn(engine: LocalEngine): GenerationLoop = GenerationLoop(
        context = context,
        agentStrings = object : AgentStrings {
            override fun retrying(retryNumber: Long, maxRetries: Int, failureReason: String) = ""
            override val planning = ""
        },
        providerManager = ProviderManager(OkHttpClient(), context).apply { registerProvider("local_llamacpp", engine) },
        json = Json { ignoreUnknownKeys = true },
        agentMemory = object : AgentMemory {
            override fun buildTools(json: Json, assistantId: Uuid, useGlobalMemory: Boolean, conversationId: String?) =
                emptyList<Tool>()

            override suspend fun prompt(
                assistantId: Uuid,
                useGlobalMemory: Boolean,
                memories: List<MemorySnapshot>,
                contextTokens: Int?,
            ) = MemoryPromptBlock(text = "", usedIds = emptyList())

            override suspend fun markUsed(ids: List<Int>) = Unit
        },
        conversationHistory = object : ConversationHistory {
            override suspend fun recentChatsPrompt(assistantId: Uuid) = ""
        },
        agentLogSink = object : AgentLogSink {
            override fun log(entry: me.rerere.ai.logging.AILogging.Generation) = Unit
        },
        systemPromptBuilder = SystemPromptBuilder(),
        turnTelemetry = object : TurnTelemetry {
            override fun recordAttempt(
                provider: ProviderSetting,
                model: Model,
                startedAt: Long,
                firstChunkAt: Long?,
                outcome: String,
                error: Throwable?,
            ) = Unit
        },
        dispatcher = StandardTestDispatcher(testScheduler),
    )

    /** llama.cpp's stand-in: each read of its stream (a retry reads it again) runs [chunks], counted. */
    private class LocalEngine(
        private val chunks: suspend FlowCollector<StreamChunk>.() -> Unit,
    ) : Provider<ProviderSetting.LlamaCppLocal> {
        val reads = AtomicInteger()

        override suspend fun listModels(providerSetting: ProviderSetting.LlamaCppLocal) = providerSetting.models

        override suspend fun generateText(
            providerSetting: ProviderSetting.LlamaCppLocal,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult = error("a chat turn streams; no helper call may reach the engine here")

        override suspend fun streamText(
            providerSetting: ProviderSetting.LlamaCppLocal,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<StreamChunk> = flow {
            reads.incrementAndGet()
            chunks()
        }

        override suspend fun generateImage(
            providerSetting: ProviderSetting,
            params: ImageGenerationParams,
        ): Flow<ImageGenerationItem> = error("not used")
    }
}
