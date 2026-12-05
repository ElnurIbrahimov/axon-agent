package me.rerere.rikkahub.service

import android.app.Application
import android.content.Context
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The approval resume holds the foreground service ("Axon is working") while it runs. The hold
 * was released only in the job's own finally, so a resume cancelled before it ever ran (Stop
 * right after Approve, /new, a deleted chat) kept the service up for the life of the process.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ApprovalResumeForegroundTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    /** Whether the engine last asked for the foreground service (start) or let it go (stop). */
    private class WatchedForeground : ChatForegroundGate {
        @Volatile var held = false
        override fun start(context: Context) {
            held = true
        }
        override fun stop(context: Context) {
            held = false
        }
        override suspend fun awaitReady() = true
    }

    @Test
    fun `an approval resume cancelled before it runs lets the foreground service go`() {
        val tool = Tool(
            name = "send_note",
            description = "test tool",
            needsApproval = { true },
            execute = { listOf(UIMessagePart.Text("sent")) },
        )
        val foreground = WatchedForeground()
        val rig = ChatEngineRig(listOf(tool), foregroundGate = foreground).also { rig = it }
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{}"), reply("done"))
        val id = rig.newChat()
        rig.send(id, "send it")
        rig.awaitState(id) { c ->
            c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending }
        }
        rig.awaitIdle(id)
        assertFalse("the parked turn let the service go", foreground.held)

        rig.drive {
            rig.service.handleToolApproval(id, "call-1", approved = true)
            assertTrue("the resume asked for the service", foreground.held)
            // /new drops the chat before the resume was ever dispatched.
            rig.service.dropSession(id)
        }
        rig.drive { kotlinx.coroutines.delay(50) }

        assertFalse("the cancelled resume still holds the foreground service", foreground.held)
        assertTrue(rig.uncaught.toString(), rig.uncaught.isEmpty())
    }
}
