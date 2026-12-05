package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.MessageRole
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
 * A background sub-agent reports back with a message that holds only its result part. The send's
 * empty-input guard counted that as empty and dropped it, so the result never reached the chat
 * that started the worker.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SubAgentResultSendScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun result(label: String) = UIMessagePart.SubAgentResult(
        runId = "run-$label",
        label = label,
        status = "SUCCEEDED",
        result = "found 3 flights under 200",
    )

    @Test
    fun `a sub-agent's result alone reaches its chat, is saved and is answered`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("It found three cheap flights."))
        val id = rig.newChat(listOf(UIMessage.user("look up flights in the background"), UIMessage.assistant("Sent a helper.")))

        rig.drive { rig.service.sendMessage(id, listOf(result("flights"))) }
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText() == "It found three cheap flights." }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val saved = rig.persisted(id)!!.currentMessages
        val report = saved.single { m -> m.parts.any { it is UIMessagePart.SubAgentResult } }
        assertEquals(MessageRole.USER, report.role)
        assertEquals("flights", report.parts.filterIsInstance<UIMessagePart.SubAgentResult>().single().label)
        assertEquals("the model was asked to answer it", 1, rig.provider.requests.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a result that comes in while a reply runs waits its turn and is not lost`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Working on it", pauseAfterChunk = 1), reply("The helper is back."))
        val id = rig.newChat()

        rig.send(id, "hi")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.drive { rig.service.sendMessage(id, listOf(result("notes"))) }
        rig.provider.gate(MODEL_ID, 1).release()
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.currentMessages.lastOrNull()?.toText() == "The helper is back." }
        rig.awaitIdle(id, timeoutMs = 10_000)

        val saved = rig.persisted(id)!!.currentMessages
        assertEquals(1, saved.count { m -> m.parts.any { it is UIMessagePart.SubAgentResult } })
        assertEquals(2, rig.provider.requests.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a result never sends the messages his Stop paused`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, reply("Working on it", pauseAfterChunk = 1), reply("unused"), reply("unused"), reply("unused"))
        val id = rig.newChat()

        rig.send(id, "hi")
        rig.awaitGate(rig.provider.gate(MODEL_ID, 1))
        rig.send(id, "one")
        rig.send(id, "two")
        rig.drive { rig.service.stopGeneration(id) }
        rig.awaitIdle(id)
        assertTrue("Stop paused his queue", rig.service.getMessageQueueFlow(id).value.paused)

        rig.drive { rig.service.sendMessage(id, listOf(result("late"))) }
        rig.drive { kotlinx.coroutines.delay(500) }

        val queue = rig.service.getMessageQueueFlow(id).value
        assertTrue("still paused", queue.paused)
        assertEquals(3, queue.messages.size)
        assertEquals("nothing went out after his Stop", 1, rig.provider.requests.size)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
