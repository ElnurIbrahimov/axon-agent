package me.rerere.rikkahub.subagent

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
 * An agent he set to "only when I name it" takes work only when his own last message names it.
 * Through the real engine's dispatch: a helper's result posted after his message (a USER message
 * the app wrote) does not hide the name he typed, and an agent he did not name is refused.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SubAgentMentionOnlyTest {

    private var rig: ChatEngineRig? = null

    @After
    fun tearDown() {
        rig?.close()
    }

    private val critic = SubAgentProfile(name = "Critic", description = "Checks claims", autoDelegate = false)

    private fun dispatchAfter(ownerText: String): SubAgentEngine.DispatchResult {
        val rig = ChatEngineRig { s ->
            s.copy(assistants = s.assistants.mapIndexed { i, a -> if (i == 0) a.copy(subAgents = listOf(critic)) else a })
        }.also { rig = it }
        rig.provider.script(MODEL_ID, *Array(10) { reply("done") })
        val result = UIMessage(
            role = MessageRole.USER,
            parts = listOf(
                UIMessagePart.SubAgentResult(runId = "run-1", label = "fares", status = "SUCCEEDED", result = "three fares"),
            ),
        )
        val chat = rig.newChat(listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(ownerText))), result))
        val lead = rig.settings.settingsFlow.value.assistants.first().id.toString()
        val engine = rig.koin.get<SubAgentEngine>()
        return rig.drive {
            engine.dispatch(lead, chat.toString(), SubAgentRequest(task = "check the fares", agentName = "Critic", runInBackground = true))
        }.also { outcome ->
            (outcome as? SubAgentEngine.DispatchResult.Ok)?.let { ok -> rig.koin.get<SubAgentRegistry>().requestCancel(ok.run.id) }
        }
    }

    @Test
    fun `a helper's result after his message does not hide the agent he named`() {
        val outcome = dispatchAfter("Scout, find the fares, then Critic checks them")

        assertTrue("$outcome", outcome is SubAgentEngine.DispatchResult.Ok)
    }

    @Test
    fun `an agent he did not name is refused`() {
        val outcome = dispatchAfter("find the fares and check them")

        val refusal = outcome as SubAgentEngine.DispatchResult.Reject
        assertEquals("owner_names_only", refusal.error)
        assertEquals("Critic works only when the owner names it", refusal.detail)
    }
}
