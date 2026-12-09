package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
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
 * Characterisation of the real ChatService through the rig (docs/references/chat-engine-test-rig.md):
 * what a send, a paused stream, a stop and an approval do today. They describe current behaviour,
 * so a later change that moves one of them is a decision, not an accident.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatEngineRigSmokeTest {

    private var rig: ChatEngineRig? = null

    private fun rig(tools: List<Tool> = emptyList()) = ChatEngineRig(tools).also { rig = it }

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun List<UIMessage>.texts() = map { it.role to it.toText() }

    @Test
    fun `a send is answered and saved`() {
        val rig = rig()
        rig.provider.script(MODEL_ID, reply("Hello there"))
        val id = rig.newChat()

        rig.send(id, "hi")
        rig.awaitIdle(id)

        val saved = rig.persisted(id)!!
        assertEquals(
            listOf(MessageRole.USER to "hi", MessageRole.ASSISTANT to "Hello there"),
            saved.currentMessages.texts(),
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a paused stream shows the partial reply, then the whole one`() {
        val rig = rig()
        rig.provider.script(MODEL_ID, reply("Hello world", pauseAfterChunk = 1))
        val id = rig.newChat()

        rig.send(id, "hi")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.awaitState(id) { it.currentMessages.lastOrNull()?.toText() == "Hello" }

        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitIdle(id)
        assertEquals("Hello world", rig.persisted(id)!!.currentMessages.last().toText())
    }

    @Test
    fun `a stop mid-stream keeps the partial reply with its stop reason`() {
        val rig = rig()
        rig.provider.script(MODEL_ID, reply("Hello world", pauseAfterChunk = 1))
        val id = rig.newChat()

        rig.send(id, "hi")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        // The provider pausing after its first chunk does not mean the chat has that chunk yet: on
        // a slow machine it can still be on its way, and a Stop then rightly keeps nothing. Stop
        // once the partial reply shows, as he would.
        rig.awaitState(id) { c ->
            c.currentMessages.lastOrNull()?.let { it.role == MessageRole.ASSISTANT && it.toText() == "Hello" } == true
        }
        rig.drive { rig.service.stopGeneration(id) }
        rig.awaitIdle(id)

        val last = rig.persisted(id)!!.currentMessages.last()
        assertEquals(MessageRole.ASSISTANT, last.role)
        assertEquals("Hello", last.toText())
        assertEquals("cancelled", last.stopReason)
    }

    @Test
    fun `an approval parks the tool, and approving runs it once`() {
        val runs = mutableListOf<String>()
        val tool = Tool(
            name = "send_note",
            description = "test tool",
            needsApproval = { true },
            execute = { input ->
                runs += input.toString()
                listOf(UIMessagePart.Text("sent"))
            },
        )
        val rig = rig(listOf(tool))
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{\"to\":\"me\"}"), reply("done"))
        val id = rig.newChat()

        rig.send(id, "send it")
        rig.awaitState(id) { c ->
            c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending }
        }
        assertEquals(emptyList<String>(), runs)

        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true) }
        rig.awaitState(id, timeoutMs = 10_000) { it.currentMessages.lastOrNull()?.toText()?.contains("done") == true }
        rig.awaitIdle(id)

        assertEquals(1, runs.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
