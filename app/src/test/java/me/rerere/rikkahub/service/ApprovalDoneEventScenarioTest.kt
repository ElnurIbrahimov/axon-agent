package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * "Generation done" is what Telegram relays (it re-posts the chat's last reply) and what reads a
 * reply aloud. Every approval tap used to emit it, so with three cards waiting two taps in the app
 * re-posted the parked reply twice before the turn even went on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ApprovalDoneEventScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `only the tap that resumes the turn reports it done`() {
        val runs = mutableListOf<String>()
        val note = Tool(
            name = "send_note",
            description = "test tool",
            needsApproval = { true },
            execute = { input ->
                runs += input.toString()
                listOf(UIMessagePart.Text("sent"))
            },
        )
        val rig = ChatEngineRig(listOf(note)).also { rig = it }
        val calls = listOf("call-1", "call-2", "call-3")
        val threeCards = GatedScriptedProvider.Step.Reply(
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = calls.mapIndexed { index, call ->
                    UIMessagePart.Tool(toolCallId = call, toolName = "send_note", input = """{"n":${index + 1}}""")
                },
            ),
        )
        rig.provider.script(MODEL_ID, threeCards, reply("All three sent."))
        val id = rig.newChat()
        rig.send(id, "send all three")
        rig.awaitState(id) { c -> c.currentMessages.flatMap { it.getTools() }.count { it.approvalState is ToolApprovalState.Pending } == 3 }
        rig.awaitIdle(id)

        val done = CopyOnWriteArrayList<Uuid>()
        val watcher = rig.scope.launch(start = CoroutineStart.UNDISPATCHED) { rig.service.generationDoneFlow.collect { done += it } }
        try {
            for (call in calls.take(2)) {
                rig.drive { rig.service.handleToolApproval(id, call, approved = true) }
                rig.awaitIdle(id)
            }
            rig.drive { }
            assertEquals("two taps with a card still waiting report nothing", emptyList<Uuid>(), done.toList())
            assertTrue("nothing ran yet", runs.isEmpty())

            rig.drive { rig.service.handleToolApproval(id, calls[2], approved = true) }
            rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText()?.endsWith("All three sent.") == true }
            rig.awaitIdle(id)
            rig.drive { }
            assertEquals("the resume reports it once", listOf(id), done.toList())

            // A second tap on the last card, after the turn went on.
            rig.drive { rig.service.handleToolApproval(id, calls[2], approved = true) }
            rig.awaitIdle(id)
            rig.drive { }
            assertEquals("a duplicate tap reports nothing", listOf(id), done.toList())
            assertEquals("and starts nothing", 2, rig.provider.requests.size)
            assertEquals(3, runs.size)
        } finally {
            watcher.cancel()
        }
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
