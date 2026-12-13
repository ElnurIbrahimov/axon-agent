package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.ProviderRetriesExhaustedException
import me.rerere.rikkahub.data.datastore.AutoCompactionThresholdMode
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A long task whose context crosses the compaction trigger again and again while it runs. One
 * assistant message holds the whole turn, so a summary that folded it put the model's own work in
 * progress into prose (none of its last tool results left raw) and split the reply in two bubbles.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MidTurnCompactionScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val compressModel = Model(modelId = "rig-compress", displayName = "Summaries")
    private val summary = "Sam asked about the time in several places."

    private fun compactingRig(tools: List<Tool>, more: (Settings) -> Settings = { it }) = ChatEngineRig(tools) { s ->
        more(
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + compressModel) },
                compressModelId = compressModel.id,
                enableAutoCompaction = true,
                autoCompactionThresholdMode = AutoCompactionThresholdMode.TOKENS,
                autoCompactionThresholdTokensK = 1,
            ),
        )
    }.also { rig = it }

    /** A read-only tool the approval policy runs unasked; each result is long and names its call. */
    private fun lookup(runs: MutableList<String>) = Tool(
        name = "get_time_info",
        description = "time",
        parameters = { InputSchema.Obj(buildJsonObject {}) },
        execute = { input ->
            runs += input.toString()
            listOf(UIMessagePart.Text("result $input " + "r".repeat(3_000)))
        },
    )

    /** Earlier exchanges for a summary to fold away. */
    private val history = (1..6).flatMap { i ->
        listOf(
            UIMessage.user("question $i " + "q".repeat(2_000)),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("answer $i " + "a".repeat(2_000)))),
        )
    }

    private val calls = (1..6).map { "c$it" }

    @Test
    fun `a long turn that crosses the trigger again and again stays one reply with every result raw`() {
        val runs = mutableListOf<String>()
        val rig = compactingRig(listOf(lookup(runs)))
        rig.provider.script(
            MODEL_ID,
            *calls.mapIndexed { index, call ->
                toolCall(call, "get_time_info", """{"n":${index + 1}}""", usage = TokenUsage(promptTokens = 5_000, completionTokens = 10, totalTokens = 5_010))
            }.toTypedArray(),
            reply("done"),
        )
        rig.provider.script(compressModel.modelId, *Array(200) { reply(summary) })
        val id = rig.newChat(history)

        rig.send(id, "look these up")
        rig.awaitState(id, timeoutMs = 30_000) { it.currentMessages.lastOrNull()?.toText()?.endsWith("done") == true }
        val live = rig.awaitIdle(id, timeoutMs = 30_000)

        // The summary was made and used: the model's later requests start from it.
        val lastAsk = rig.provider.requests.last { it.modelId == MODEL_ID }
        assertTrue("the turn went on from the summary", lastAsk.messages.any { it.toText().contains(summary) })
        val turn = live.currentMessages.dropWhile { it.toText() != "look these up" }.drop(1)
        assertEquals("one reply for the whole turn: ${turn.map { it.role to it.toText().take(40) }}", 1, turn.size)
        val results = turn.single().getTools().filter { it.toolName == "get_time_info" }
        assertEquals("no result lost", calls, results.map { it.toolCallId })
        assertTrue("every result raw", results.all { it.isExecuted && it.output.joinToString { p -> (p as? UIMessagePart.Text)?.text.orEmpty() }.startsWith("result") })
        // The model's last request (before "done") still read the turn's own results word for word.
        val sentRaw = lastAsk.messages.flatMap { it.getTools() }.filter { it.isExecuted }.map { it.toolCallId }
        assertTrue("the last five results went out raw: $sentRaw", sentRaw.containsAll(calls.takeLast(5)))
        assertEquals("each call ran once", 6, runs.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a mid-turn summary is written from the loop's copy, not a chat a step behind`() {
        val rig = compactingRig(emptyList())
        rig.provider.script(compressModel.modelId, *Array(200) { reply(summary) })
        val ask = UIMessage.user("look these up")
        fun ran(call: String) = UIMessagePart.Tool(
            toolCallId = call,
            toolName = "get_time_info",
            input = "{}",
            output = listOf(UIMessagePart.Text("result $call " + "r".repeat(3_000))),
        )
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(ran("c1")))
        // The chat as the collector last wrote it: the first call's result only.
        val id = rig.newChat(history + ask + reply)
        // The loop's own copy: the second call has run too.
        val loopCopy = rig.service.getConversationFlow(id).value.let { chat ->
            val node = chat.messageNodes.last()
            chat.copy(messageNodes = chat.messageNodes.dropLast(1) + node.copy(messages = listOf(reply.copy(parts = listOf(ran("c1"), ran("c2"))))))
        }

        val view = rig.drive {
            val settings = rig.settings.settingsFlow.value
            rig.service.compactionController.prepareMessagesForGeneration(
                conversation = loopCopy,
                settings = settings,
                assistant = settings.getCurrentAssistant(),
                model = settings.findModelById(settings.chatModelId)!!,
                processingStatus = MutableStateFlow<String?>(null),
                force = true,
                midTurnReplyId = reply.id,
            )
        }

        val tail = view.messages.last()
        assertEquals("the reply being written is the tail, not folded", reply.id, tail.id)
        assertEquals("with the step that just ran", listOf("c1", "c2"), tail.getTools().map { it.toolCallId })
        assertEquals("the request stays word for word", "look these up", view.messages[view.messages.size - 2].toText())
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a turn whose own results overflow the window again and again stays one reply and finishes`() {
        val runs = mutableListOf<String>()
        // A note of 2K tokens: room for each folded call's record.
        val rig = compactingRig(listOf(lookup(runs))) { it.copy(contextCompactionTargetTokensK = 2) }
        // About eight results fit the model's window; the turn reads twelve.
        rig.provider.maxRequestChars = 24_000
        val twelve = (1..12).map { "c$it" }
        rig.provider.script(
            MODEL_ID,
            *twelve.mapIndexed { index, call ->
                toolCall(call, "get_time_info", """{"n":${index + 1}}""", usage = TokenUsage(promptTokens = 5_000, completionTokens = 10, totalTokens = 5_010))
            }.toTypedArray(),
            reply("done"),
        )
        rig.provider.script(compressModel.modelId, *Array(200) { reply(summary) })
        // Nothing before the request to fold: only the reply itself can make room.
        val id = rig.newChat()

        rig.send(id, "look these up")
        rig.awaitState(id, timeoutMs = 30_000) { it.currentMessages.lastOrNull()?.toText()?.endsWith("done") == true }
        val live = rig.awaitIdle(id, timeoutMs = 30_000)

        assertEquals("no request went over the window", 0, rig.provider.refusedTooLong.get())
        val turn = live.currentMessages.dropWhile { it.toText() != "look these up" }.drop(1)
        assertEquals("one reply for the whole turn: ${turn.map { it.role to it.toText().take(40) }}", 1, turn.size)
        val stored = rig.persisted(id)!!.currentMessages.last().getTools().filter { it.toolName == "get_time_info" }
        assertEquals("the chat keeps every call and result", twelve, stored.map { it.toolCallId })
        assertTrue(stored.all { it.isExecuted })
        // The last request: the newest five results raw, the older ones in the note before them.
        val lastAsk = rig.provider.requests.last { it.modelId == MODEL_ID }
        val sentRaw = lastAsk.messages.flatMap { it.getTools() }.filter { it.isExecuted }.map { it.toolCallId }
        assertTrue("the newest five went out raw: $sentRaw", sentRaw.containsAll(twelve.takeLast(5)))
        assertTrue("the older ones were folded: $sentRaw", "c1" !in sentRaw)
        val note = lastAsk.messages.single { it.toText().contains(me.rerere.rikkahub.data.ai.ContextCompactionView.FOLDED_STEPS_INTRO) }
        assertTrue("the note keeps the older calls' record", note.toText().contains("Call ID: c1"))
        assertEquals("each call ran once", 12, runs.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a failure after the reply's older steps were folded can still fail over`() {
        val runs = mutableListOf<String>()
        val fallback = Model(modelId = "rig-fallback", displayName = "Fallback", abilities = listOf(ModelAbility.TOOL))
        val rig = compactingRig(listOf(lookup(runs))) { s ->
            s.copy(
                providers = s.providers.map { p -> (p as ProviderSetting.OpenAI).copy(models = p.models + fallback) },
                assistants = s.assistants.map { it.copy(fallbackModelIds = listOf(fallback.id)) },
            )
        }
        // Six steps, each a line and a call: after the sixth result the first step is folded.
        fun step(n: Int) = GatedScriptedProvider.Step.Reply(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text("Looking up $n."),
                    UIMessagePart.Tool(toolCallId = "c$n", toolName = "get_time_info", input = """{"n":$n}"""),
                ),
                usage = TokenUsage(promptTokens = 5_000, completionTokens = 10, totalTokens = 5_010),
            ),
        )
        val down = ProviderRetriesExhaustedException("gave up", HttpException("unavailable", statusCode = 503))
        rig.provider.script(MODEL_ID, *(1..6).map { step(it) }.toTypedArray(), GatedScriptedProvider.Step.Fail(down))
        rig.provider.script(fallback.modelId, reply("done"))
        rig.provider.script(compressModel.modelId, *Array(200) { reply(summary) })
        val id = rig.newChat()

        rig.send(id, "look these up")
        rig.awaitIdle(id, timeoutMs = 30_000)

        // The failed step wrote nothing; the words of the steps before it are finished and stay.
        val asked = rig.provider.requests.map { it.modelId }
        assertTrue("the turn went on with the backup: $asked", fallback.modelId in asked)
        assertEquals("each call ran once", 6, runs.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
