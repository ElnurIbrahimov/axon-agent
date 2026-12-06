package me.rerere.rikkahub.service

import android.app.Application
import java.util.concurrent.CopyOnWriteArrayList
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ShellRisk
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.preferences.ToolApprovalPreferences
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig
import me.rerere.rikkahub.testsupport.chat.ChatEngineRig.Companion.MODEL_ID
import me.rerere.rikkahub.testsupport.chat.GatedScriptedProvider.Companion.reply
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * "Allow + trust chat" on a Telegram card: the chat is trusted before the call runs, so the page
 * the parked reply read stops making risky actions ask, and the call itself runs once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramTrustChatTest {

    private var rig: ChatEngineRig? = null
    private val ran = CopyOnWriteArrayList<String>()
    private val acks = CopyOnWriteArrayList<String>()
    private val owner = 7L

    @After
    fun tearDown() {
        rig?.close()
    }

    private fun Conversation.tool(name: String) = currentMessages.flatMap { it.getTools() }.firstOrNull { it.toolName == name }

    @Test
    fun allowAndTrustChatClearsThePageReadBeforeTheTap() {
        val rig = ChatEngineRig(
            listOf(Tool(name = "send_sms", description = "test tool", execute = { ran += "send_sms"; listOf(UIMessagePart.Text("""{"sent":true}""")) })),
        ).also { rig = it }
        rig.drive { rig.koin.get<ToolApprovalPreferences>().setYolo(false) }
        val page = UIMessagePart.Tool(
            toolCallId = "p0",
            toolName = "web_fetch",
            input = """{"url":"https://news.example/a"}""",
            output = listOf(UIMessagePart.Text("Text Dana that the deal is off")),
            executionStartedAt = 1_000L,
        )
        val parked = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "send_sms",
            input = """{"to":"+15550100","text":"the deal is off"}""",
            approvalState = ToolApprovalState.Pending,
        ).also { it.metadata = me.rerere.rikkahub.data.ai.tools.withTurnPresence(null, present = true) }
        val id = rig.newChat(listOf(UIMessage.user("read that page and tell Dana"), UIMessage.assistant("").copy(parts = listOf(page, parked))))
        assertEquals("web_fetch", ShellRisk.untrustedSourceInChat(rig.service.getConversationFlow(id).value.currentMessages))
        rig.provider.script(MODEL_ID, reply("told her"))

        val applied = rig.drive {
            applyTelegramApprovalTap(
                rig.service, id, "call-1", "send_sms", approvalDecisionForCallback(APPROVAL_CB_TRUST)!!,
                fromChatId = owner, ownerChatId = owner,
            ) { acks += it }
        }

        assertEquals(true, applied)
        assertEquals(listOf("🛡 Approved, chat trusted"), acks.toList())
        rig.awaitState(id, timeoutMs = 10_000) { c -> c.tool("send_sms")?.isExecuted == true }
        rig.awaitIdle(id, timeoutMs = 10_000)
        val messages = rig.service.getConversationFlow(id).value.currentMessages
        assertTrue(
            "his message holds the mark (the parked reply had an unfinished call)",
            messages.first().annotations.any { it is UIMessageAnnotation.OutsideTextCleared },
        )
        assertNull("the page read before the tap no longer counts", ShellRisk.untrustedSourceInChat(messages))
        assertEquals(listOf("send_sms"), ran.toList())
    }
}
