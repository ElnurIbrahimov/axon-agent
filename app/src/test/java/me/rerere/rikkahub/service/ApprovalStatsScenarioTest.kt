package me.rerere.rikkahub.service

import android.app.Application
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.preferences.ToolApprovalStatsStore
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.toolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * F.2: the approval statistics, through the real engine (it was a read-the-source pin). A decision
 * is counted under the tool that was shown, never under a name the approving client passes in:
 * that name was how a paired web client could steer a grant to a tool the owner never saw.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ApprovalStatsScenarioTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    @Test
    fun `an approval is counted under the tool that was shown`() {
        val tool = Tool(
            name = "send_note",
            description = "test tool",
            needsApproval = { true },
            execute = { listOf(UIMessagePart.Text("sent")) },
        )
        val rig = ChatEngineRig(listOf(tool)).also { rig = it }
        // The store is one file for the whole test process: other tests' decisions are cleared first.
        val stats = rig.koin.get<ToolApprovalStatsStore>()
        rig.drive { stats.current().entries.keys.forEach { stats.clear(it) } }
        rig.provider.script(MODEL_ID, toolCall("call-1", "send_note", "{}"), reply("done"))
        val id = rig.newChat()
        rig.send(id, "send it")
        rig.awaitState(id) { c ->
            c.currentMessages.flatMap { it.getTools() }.any { it.approvalState is ToolApprovalState.Pending }
        }

        rig.drive { rig.service.handleToolApproval(id, "call-1", approved = true, toolName = "workspace_shell") }
        rig.awaitIdle(id)

        val entries = rig.waitForStats(stats)
        assertEquals(setOf("send_note"), entries.keys)
        assertFalse(entries.containsKey("workspace_shell"))
    }

    /** The count is written off the turn (NonCancellable); poll until it lands. */
    private fun ChatEngineRig.waitForStats(stats: ToolApprovalStatsStore): Map<String, *> {
        repeat(50) {
            val entries = drive { stats.current() }.entries
            if (entries.isNotEmpty()) return entries
            drive { kotlinx.coroutines.delay(50) }
        }
        return drive { stats.current() }.entries
    }
}
