package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.dropMidway
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * E5 picks a reply up once after its stream failed mid-way. It used to do that through Continue,
 * which starts a new job and cancels the running one, the job running this very code: the turn's
 * ticket ended there, so Telegram posted the half reply as the answer (the rest came later as a
 * second message), and the queue that the failure paused was never resumed.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AutoContinueInlineScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `a reply picked up after a failed stream finishes in the same turn`() {
        val rig = ChatEngineRig().also { rig = it }
        // A 503 is not a dropped connection, so the resume does not take it; E5 does.
        rig.provider.script(MODEL_ID, dropMidway("Hello world", HttpException("overloaded", statusCode = 503)), reply(" world"))
        val id = rig.newChat()

        var answerAtFinish: String? = null
        val ticket = rig.drive { rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("hi"))) }
        ticket.finished.invokeOnCompletion {
            answerAtFinish = rig.service.getConversationFlow(id).value.currentMessages.last().toText()
        }
        rig.awaitIdle(id, timeoutMs = 10_000)
        rig.awaitState(id) { ticket.finished.isCompleted }

        assertEquals("the turn ends with the whole answer", "Hello world", answerAtFinish)
        assertEquals("one request, one continuation", 2, rig.provider.requests.size)
        val saved = rig.persisted(id)!!.currentMessages.last()
        assertEquals("Hello world", saved.toText())
        assertNull(saved.stopReason)
        assertFalse(
            "the queue the failure paused runs again",
            rig.service.getOrCreateSession(id).messageQueue.state.value.paused,
        )
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the auto-continue undoes its own pause but never releases kept messages`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, dropMidway(" and the rest.", HttpException("overloaded", statusCode = 503)), reply(" rest."))
        val cut = UIMessage.assistant("The first half").copy(stopReason = "truncated")
        val id = rig.newChat(listOf(UIMessage.user("q"), cut))
        // What he queued before the app closed is held by its mark, in a queue that is not paused.
        rig.service.getOrCreateSession(id).messageQueue.enqueue(listOf(UIMessagePart.Text("kept from before")), restored = true)

        rig.drive { rig.service.continueAtMessage(id, cut) }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("the reply was continued once, and nothing else was sent", 2, rig.provider.requests.size)
        val state = rig.service.queueState(id)!!
        assertFalse("the pause its own failure made is undone", state.paused)
        assertTrue("the kept message still waits for his Resume", state.messages.single().restored)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `the auto-continue leaves a queue that was paused before it paused`() {
        val rig = ChatEngineRig().also { rig = it }
        rig.provider.script(MODEL_ID, dropMidway(" and the rest.", HttpException("overloaded", statusCode = 503)), reply(" rest."))
        val cut = UIMessage.assistant("The first half").copy(stopReason = "truncated")
        val id = rig.newChat(listOf(UIMessage.user("q"), cut))
        // A queue paused before the continuation (Stop), holding a message kept from before the app closed.
        val queue = rig.service.getOrCreateSession(id).messageQueue
        queue.pause()
        queue.enqueue(listOf(UIMessagePart.Text("kept from before")), restored = true)

        rig.drive { rig.service.continueAtMessage(id, cut) }
        rig.awaitIdle(id, timeoutMs = 10_000)

        assertEquals("the reply was continued once", 2, rig.provider.requests.size)
        val state = rig.service.queueState(id)!!
        assertTrue("the queue stays paused", state.paused)
        assertTrue("the kept message still waits for his Resume", state.messages.single().restored)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
