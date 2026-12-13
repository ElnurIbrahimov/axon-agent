package me.rerere.rikkahub.service

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Re-run on an old tool call, then a message while it still runs. The message's turn started at
 * once and wrote its own older copy of the chat back at every chunk, so the re-run's new result was
 * replaced by the old one although Re-run reported success. The re-run now holds the chat like a
 * turn: the message waits behind it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RerunDuringTurnScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `a message sent during a re-run does not overwrite its result`() {
        val running = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val lookup = Tool(
            name = "get_time_info",
            description = "time",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = {
                // Only the re-run calls it: the chat's first result was written before.
                running.complete(Unit)
                finish.await()
                listOf(UIMessagePart.Text("""{"time":"13:00"}"""))
            },
        )
        val rig = ChatEngineRig(listOf(lookup)).also { rig = it }
        val asked = UIMessage.user("what time is it?")
        val answered = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call-1",
                    toolName = "get_time_info",
                    input = "{}",
                    output = listOf(UIMessagePart.Text("""{"time":"12:00"}""")),
                ),
                UIMessagePart.Text("It is 12:00."),
            ),
        )
        val id = rig.newChat(listOf(asked, answered))

        val rerun = rig.scope.async { rig.service.rerunTool(id, "call-1") }
        rig.awaitValue(what = { "the re-run never started" }) { running.isCompleted.takeIf { it } }
        rig.provider.script(MODEL_ID, reply("Still 13:00, as the clock says.", pauseAfterChunk = 1))
        rig.send(id, "and now?")
        finish.complete(Unit)
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1), timeoutMs = 10_000)
        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals(ChatService.RerunToolResult.Success, rig.drive { rerun.await() })
        val output = { c: me.rerere.rikkahub.data.model.Conversation ->
            c.currentMessages.flatMap { it.getTools() }.single { it.toolCallId == "call-1" }
                .output.joinToString { (it as? UIMessagePart.Text)?.text.orEmpty() }
        }
        assertTrue("the re-run's result stands in the chat", output(rig.service.getConversationFlow(id).value).contains("13:00"))
        assertTrue("and on disk", output(rig.persisted(id)!!).contains("13:00"))
        val sent = rig.provider.requests.single { it.modelId == MODEL_ID }.messages.flatMap { it.getTools() }
            .single { it.toolCallId == "call-1" }.output.joinToString { (it as? UIMessagePart.Text)?.text.orEmpty() }
        assertTrue("the message's turn read the new result: $sent", sent.contains("13:00"))
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
