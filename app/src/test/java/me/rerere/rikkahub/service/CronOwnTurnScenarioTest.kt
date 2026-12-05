package me.rerere.rikkahub.service

import android.app.Application
import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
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
 * The ChatService half of a cron run that follows its own turn: a run sent into a chat parked on
 * an approval waits in the queue and never starts; the run sees that and takes its message back,
 * so it does not run later, unmarked, as an interactive turn once he answers the old approval.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CronOwnTurnScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `a run sent into a parked chat never starts and is taken back`() {
        val tool = Tool(
            name = "calendar_write",
            description = "test tool",
            needsApproval = { true },
            execute = { listOf(UIMessagePart.Text("written")) },
        )
        val rig = ChatEngineRig(listOf(tool)).also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "calendar_write", "{}"))
        val id = rig.newChat()
        rig.send(id, "add lunch")
        rig.awaitState(id) { c ->
            c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending }
        }
        rig.awaitIdle(id)

        val ticket = rig.drive {
            rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("the brief")), appOrigin = AppOrigin.SCHEDULED_JOB)
        }
        val waited = rig.drive { awaitOwnTurn(ticket, startWaitMs = 200L, finishWaitMs = 1_000L) }
        assertEquals(OwnTurnWait.NOT_STARTED, waited)
        assertEquals("it waits behind the approval", 1, rig.service.queueState(id)!!.messages.size)

        assertTrue(rig.drive { rig.service.withdrawQueued(id, ticket) })
        assertTrue("the queue is empty again", rig.service.queueState(id)!!.messages.isEmpty())
        assertTrue("the ticket ends", ticket.finished.isCompleted)
        assertFalse("taken back once", rig.drive { rig.service.withdrawQueued(id, ticket) })
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }

    @Test
    fun `a run stopped before its message was saved is back in the queue when its ticket ends`() {
        val rig = ChatEngineRig().also { rig = it }
        val id = rig.newChat()

        var queuedWhenTicketEnded: Boolean? = null
        val ticket = rig.drive {
            rig.service.sendMessageForTurn(id, listOf(UIMessagePart.Text("the brief")), appOrigin = AppOrigin.SCHEDULED_JOB).also { t ->
                t.finished.invokeOnCompletion {
                    queuedWhenTicketEnded = rig.service.queueState(id)?.messages?.any { it.ticket === t }
                }
                // Stopped before the send job ran: the message is put back at the head of the queue.
                rig.service.stopGeneration(id)
            }
        }
        rig.awaitIdle(id)

        assertEquals(
            "the worker sees the ticket end only once the message is back, so it can take it out",
            true,
            queuedWhenTicketEnded,
        )
        assertEquals(OwnTurnWait.NOT_STARTED, rig.drive { awaitOwnTurn(ticket, startWaitMs = 200L, finishWaitMs = 200L) })
        assertTrue(rig.drive { rig.service.withdrawQueued(id, ticket) })
        assertTrue("no orphan left behind", rig.service.queueState(id)!!.messages.isEmpty())
        assertTrue("nothing was sent", rig.provider.requests.isEmpty())
    }

    @Test
    fun `reading a queue or taking a message back opens no session`() {
        val rig = ChatEngineRig().also { rig = it }
        val unknown = Uuid.random()
        assertNull(rig.service.queueState(unknown))
        assertFalse(rig.service.withdrawQueued(unknown, TurnTicket()))
        assertNull("still no session", rig.service.queueState(unknown))
    }
}
