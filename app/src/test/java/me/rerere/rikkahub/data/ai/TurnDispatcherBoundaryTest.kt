package me.rerere.rikkahub.data.ai

import android.app.Application
import java.util.Collections
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationLoopHarness.Companion.toolCall
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The turn runs on its own dispatcher (IO on the phone) and the chat collects it on Main, so a
 * buffer sits between them and the collector can lag. Both tests keep that boundary (the engine's
 * rig with the loop on IO; the loop's own default dispatcher, collected on the test thread), and the
 * collector is made slow on purpose, as a busy Main is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TurnDispatcherBoundaryTest {

    private val context get() = RuntimeEnvironment.getApplication()

    private fun tool(name: String, events: MutableList<String>) = Tool(
        name = name,
        description = "",
        execute = { _: JsonElement ->
            events += "ran:$name"
            listOf(UIMessagePart.Text("did $name"))
        },
    )

    @Test
    fun `a call with side effects runs only once its started mark is on disk`() {
        // The engine as on the phone: the turn on IO, ChatService collecting it on Main (the test
        // thread), the stream's buffer between them. The started mark is saved by ChatService's own
        // collector (needsImmediatePersist), which the loop waits for before running the call.
        var rig: ChatEngineRig? = null
        try {
            var conversation: Uuid? = null
            var markOnDiskWhenRun: Boolean? = null
            val note = Tool(
                name = "send_note",
                description = "test tool",
                needsApproval = { true },
                execute = {
                    // What a process killed right now would come back to, read straight from the
                    // database on this thread: the rig's DAO calls queue on Main behind the save.
                    val rows = rig!!.db.openHelper.readableDatabase.query(
                        "SELECT messages FROM message_node WHERE conversation_id = ?",
                        arrayOf(conversation!!.toString()),
                    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
                    markOnDiskWhenRun = rows.any { it.contains("\"c1\"") && Regex("\"executionStartedAt\":[0-9]").containsMatchIn(it) }
                    listOf(UIMessagePart.Text("sent"))
                },
            )
            val engine = ChatEngineRig(listOf(note), loopDispatcher = Dispatchers.IO).also { rig = it }
            engine.drive { engine.koin.get<ToolApprovalPreferences>().setYolo(true) }
            // The call's reply waits after its last chunk, so the test decides when the loop goes on.
            engine.provider.script(
                MODEL_ID,
                GatedScriptedProvider.Step.Reply(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Tool(toolCallId = "c1", toolName = "send_note", input = "{}")),
                    ),
                    pauseAfterChunk = 4,
                ),
                reply("done"),
            )
            val id = engine.newChat().also { conversation = it }
            engine.send(id, "send it")
            val gate = engine.provider.gate(MODEL_ID, 1)
            engine.awaitGate(gate)
            // Main is busy for a moment (a long frame) while the loop, on its own thread, ends the
            // step, marks the call started and gets to running it.
            gate.release()
            Thread.sleep(500)
            engine.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText()?.endsWith("done") == true }
            engine.awaitIdle(id)

            assertEquals("the started mark was on disk when the call ran", true, markOnDiskWhenRun)
            assertTrue(engine.uncaught.toString(), engine.uncaught.isEmpty())
        } finally {
            // The YOLO switch is one store for the whole test run: left on, every later class's
            // approval scenarios ran their tools unasked and waited for a card that never came.
            rig?.let { r -> r.drive { r.koin.get<ToolApprovalPreferences>().setYolo(false) } }
            rig?.close()
        }
    }

    @Test
    fun `a turn's failure reaches a slow collector behind every chunk before it`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val harness = GenerationLoopHarness(context, listOf(toolCall("c1", "search_web", "{}")), stream = true)
        // The request after the tool round is refused as too long.
        harness.provider.failures[2] = IllegalStateException("This model's maximum context length is 8192 tokens")
        val received = mutableListOf<List<UIMessage>>()

        val failure = runCatching {
            harness.loop.generateText(
                settings = harness.settings,
                model = harness.model,
                messages = listOf(UIMessage.user("q")),
                assistant = harness.assistant,
                tools = listOf(tool("search_web", events)),
                isToolAutoApproved = { _, _, _ -> true },
                probeTarget = { _, _, _ -> null },
            ).collect { chunk ->
                received += (chunk as GenerationChunk.Messages).messages
                // Main is busy for a moment while the turn runs on: its tool round, then the failure.
                if (received.size == 1) delay(500)
            }
        }.exceptionOrNull()

        assertTrue(
            "the turn's own failure: $failure",
            generateSequence(failure) { it.cause }.any { it.message.orEmpty().contains("maximum context length") },
        )
        assertEquals("the tool ran", listOf("ran:search_web"), events.toList())
        val last = received.last().flatMap { it.getTools() }
        assertTrue(
            "the chunk with the tool's result arrived before the failure: ${received.size} chunks",
            last.any { it.toolCallId == "c1" && it.isExecuted },
        )
    }
}
