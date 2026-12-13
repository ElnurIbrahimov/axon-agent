package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A call waiting for his approval when the phone kills the app. The first launch after used to
 * cancel it in his name ("cancelled by user"), and his Approve from Telegram or the shade then did
 * nothing at all. It now waits on; a tap on a call that no longer waits says so.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ApprovalRestartScenarioTest {

    private val rigs = mutableListOf<ChatEngineRig>()

    @After
    fun tearDown() {
        rigs.asReversed().forEach { it.close() }
    }

    private fun note(runs: MutableList<String>) = Tool(
        name = "send_note",
        description = "test tool",
        needsApproval = { true },
        execute = { input ->
            runs += input.toString()
            listOf(UIMessagePart.Text("sent"))
        },
    )

    private fun Conversation.call() = currentMessages.flatMap { it.getTools() }.firstOrNull { it.toolCallId == "call-1" }

    @Test
    fun `an approval survives a restart and Approve then resumes the turn`() {
        val runs = mutableListOf<String>()
        val before = ChatEngineRig(listOf(note(runs))).also { rigs += it }
        before.provider.script(MODEL_ID, toolCall("call-1", "send_note", """{"to":"me"}"""))
        val id = before.newChat()
        before.send(id, "send it")
        before.awaitState(id) { it.call()?.approvalState is ToolApprovalState.Pending }
        before.awaitIdle(id)
        assertTrue("saved waiting", before.persisted(id)!!.call()?.isPending == true)
        val database = before.endProcess()

        val after = ChatEngineRig(listOf(note(runs)), database = database).also { rigs += it }
        after.provider.script(MODEL_ID, reply("Sent."))
        // The first launch's sweep over chats left waiting by a killed process.
        after.drive { after.service.repairOrphanedPendingToolsOnBoot() }

        assertTrue("still waiting on disk: ${after.persisted(id)!!.call()}", after.persisted(id)!!.call()?.isPending == true)
        assertTrue("and for a tap", after.drive { after.service.isToolApprovalPending(id, "call-1") })
        after.drive { after.service.handleToolApproval(id, "call-1", approved = true) }
        after.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText()?.endsWith("Sent.") == true }
        after.awaitIdle(id)

        assertEquals("ran once, after the restart", 1, runs.size)
        assertTrue(after.persisted(id)!!.call()?.isExecuted == true)
        assertTrue(after.uncaught.toString(), after.uncaught.isEmpty())
    }

    @Test
    fun `a tap on a call already answered says so and changes nothing`() {
        val runs = mutableListOf<String>()
        val rig = ChatEngineRig(listOf(note(runs))).also { rigs += it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", """{"to":"me"}"""), reply("Sent."))
        val id = rig.newChat()
        rig.send(id, "send it")
        rig.awaitState(id) { it.call()?.approvalState is ToolApprovalState.Pending }
        assertTrue(rig.drive { rig.service.isToolApprovalPending(id, "call-1") })
        // Answered in the app.
        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText()?.endsWith("Sent.") == true }
        rig.awaitIdle(id)
        val requests = rig.provider.requests.size

        // The Telegram card for the same call, tapped afterwards.
        assertFalse(rig.drive { rig.service.isToolApprovalPending(id, "call-1") })
        val acks = mutableListOf<String>()
        val owner = 42L
        val applied = rig.drive {
            applyTelegramApprovalTap(
                rig.service, id, "call-1", "send_note", approvalDecisionForCallback(APPROVAL_CB_ONCE)!!,
                fromChatId = owner, ownerChatId = owner,
            ) { acks += it }
        }
        rig.awaitIdle(id)

        assertEquals(false, applied)
        assertEquals(listOf(APPROVAL_ALREADY_HANDLED), acks.toList())
        // The app's other cards (the waiting lane, the assist panel, voice) answer through the same
        // check: a Deny on the answered call is refused as handled and changes nothing.
        assertFalse(rig.drive { rig.service.answerToolApproval(id, "call-1", approved = false, toolName = "send_note") })
        rig.awaitIdle(id)
        assertTrue("still approved and run", rig.service.getConversationFlow(id).value.call()?.isExecuted == true)
        assertEquals("nothing ran again", 1, runs.size)
        assertEquals("no new request", requests, rig.provider.requests.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a second answer to a question already answered says so and changes nothing`() {
        val ask = Tool(name = "ask_user", description = "test tool", needsApproval = { true }, execute = { listOf(UIMessagePart.Text("{}")) })
        val rig = ChatEngineRig(listOf(ask)).also { rigs += it }
        val question = UIMessagePart.Tool(
            toolCallId = "ask-1",
            toolName = "ask_user",
            input = """{"questions":[{"id":"q0","question":"Morning or evening?"}]}""",
            approvalState = ToolApprovalState.Pending,
        )
        rig.provider.script(MODEL_ID, reply("Morning it is."))
        val id = rig.newChat(
            listOf(
                me.rerere.ai.ui.UIMessage.user("plan my run"),
                me.rerere.ai.ui.UIMessage.assistant("").copy(parts = listOf(question)),
            ),
        )
        val first = """{"answers":{"q0":"morning"}}"""

        // Answered in the app...
        assertTrue(rig.drive { rig.service.answerToolApproval(id, "ask-1", approved = true, answer = first) })
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText()?.endsWith("Morning it is.") == true }
        rig.awaitIdle(id)
        // ...then again from another surface (the Telegram question, a second tap).
        val again = rig.drive {
            rig.service.answerToolApproval(id, "ask-1", approved = true, answer = """{"answers":{"q0":"evening"}}""")
        }
        rig.awaitIdle(id)

        assertFalse("already handled", again)
        val state = rig.persisted(id)!!.currentMessages.flatMap { it.getTools() }.single { it.toolCallId == "ask-1" }.approvalState
        assertEquals("the first answer stands", ToolApprovalState.Answered(first), state)
        assertEquals("no new request", 1, rig.provider.requests.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
