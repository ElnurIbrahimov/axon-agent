package me.rerere.rikkahub.service

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Who may answer a Telegram approval card, and what the card offers.
 *
 * Whitelisting a group chat id made every member of that group an approver - including the
 * "Always" button, an app-wide standing grant. Approvals now need the SENDER on the whitelist,
 * and Telegram offers no permanent grant at all (the web companion never did).
 */
class TelegramApprovalCallbackTest {

    private val ownerId = 1001L
    private val groupId = -2002L

    @Test
    fun `a member of a whitelisted group who is not whitelisted cannot approve`() {
        assertFalse(isAuthorizedCallbackSender(sender = 3003L, whitelist = setOf(groupId)))
    }

    @Test
    fun `a whitelisted person can approve wherever the card is`() {
        assertTrue(isAuthorizedCallbackSender(sender = ownerId, whitelist = setOf(ownerId, groupId)))
    }

    @Test
    fun `a callback without a sender is refused`() {
        assertFalse(isAuthorizedCallbackSender(sender = null, whitelist = setOf(ownerId)))
    }

    private fun buttonLabels(toolName: String): List<String> =
        buildApprovalKeyboard("call-1", toolName)["inline_keyboard"]!!.jsonArray
            .flatMap { row -> row.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content } }

    @Test
    fun `the keyboard never offers Always`() {
        listOf("tap", "write_text_file", "termux_run_command", "mcp_add").forEach { tool ->
            assertTrue("$tool: ${buttonLabels(tool)}", buttonLabels(tool).none { it.contains("Always") })
        }
    }

    @Test
    fun `allow for this chat is offered only where a chat grant is honoured`() {
        assertTrue(buttonLabels("tap").any { it.contains("this chat") })
        // The install tools ignore chat grants, so the button would promise something false.
        assertFalse(buttonLabels("mcp_add").any { it.contains("this chat") })
        // A per-call-consent tool that honours a chat grant now offers it.
        assertTrue(buttonLabels("web_fetch").any { it.contains("this chat") })
    }

    @Test
    fun `a shell tool's grant is offered for the task, not the chat`() {
        // A shell grant ends with the task (ToolApprovalAllowList); the button says what it does.
        assertTrue(buttonLabels("termux_run_command").any { it.contains("this task") })
        assertFalse(buttonLabels("termux_run_command").any { it.contains("this chat") })
    }

    @Test
    fun `C1, a read of one host offers that host for the task`() {
        val read = me.rerere.ai.ui.UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "termux_run_command",
            input = """{"command":"curl -s https://api.example.com/v1"}""",
        )
        val host = me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.hostGrantOffered(read)
        val labels = buildApprovalKeyboard("call-1", read.toolName, hostGrant = host)["inline_keyboard"]!!.jsonArray
            .flatMap { row -> row.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content } }
        assertTrue(labels.toString(), "💬 Allow api.example.com for this task" in labels)
        val upload = read.copy(input = """{"command":"curl -s -d x=1 https://api.example.com/v1"}""")
        assertEquals("a write offers no host", null, me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.hostGrantOffered(upload))
    }

    @Test
    fun `every button fits Telegram's 64-byte callback limit even for a long tool-call id`() {
        // Telegram rejects the WHOLE message when one button's callback_data exceeds 64 bytes, so
        // a long id (an MCP tool name inside a generated id) meant no card at all and a turn
        // parked until /stop.
        val longId = "gemini-1a2b3c4d-mcp__home_assistant__set_climate_temperature_for_zone-0"
        val data = buildApprovalKeyboard(longId, "mcp__home_assistant__set_climate_temperature_for_zone")["inline_keyboard"]!!
            .jsonArray.flatMap { row -> row.jsonArray.map { it.jsonObject["callback_data"]!!.jsonPrimitive.content } }
        data.forEach { assertTrue("$it is ${it.toByteArray().size} bytes", it.toByteArray().size <= 64) }
        // ...and each one still leads back to the tool call it answers.
        data.forEach { assertEquals(longId, resolveCallbackToolCallId(it.substringAfter(":").substringAfter(":"))) }
    }

    @Test
    fun `a short tool-call id is carried as is`() {
        val data = buildApprovalKeyboard("call_abc", "tap")["inline_keyboard"]!!
            .jsonArray.first().jsonArray.first().jsonObject["callback_data"]!!.jsonPrimitive.content
        assertEquals("${APPROVAL_CB_PREFIX}${APPROVAL_CB_ONCE}:call_abc", data)
    }

    @Test
    fun `an Always tap from an old keyboard is refused, not applied`() {
        assertNull(approvalDecisionForCallback(APPROVAL_CB_ALWAYS))
        assertEquals(ChatService.ApprovalScope.ChatScope, approvalDecisionForCallback(APPROVAL_CB_CHAT)?.scope)
        assertEquals(false, approvalDecisionForCallback(APPROVAL_CB_DENY)?.approved)
    }

    @Test
    fun `allow and trust chat is offered only while the chat holds outside text, on its own letter`() {
        fun buttons(outsideText: Boolean, id: String = "call-1") =
            buildApprovalKeyboard(id, "send_sms", outsideText = outsideText)["inline_keyboard"]!!.jsonArray
                .flatMap { row -> row.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content to it.jsonObject["callback_data"]!!.jsonPrimitive.content } }
        assertTrue(buttons(outsideText = true).toString(), "🛡 Allow + trust chat" to "${APPROVAL_CB_PREFIX}${APPROVAL_CB_TRUST}:call-1" in buttons(outsideText = true))
        assertFalse(buttons(outsideText = false).any { it.first.contains("trust") })
        assertTrue("not the old Always letter", APPROVAL_CB_TRUST != APPROVAL_CB_ALWAYS)
        val trust = approvalDecisionForCallback(APPROVAL_CB_TRUST)!!
        assertTrue(trust.approved && trust.trustChat)
        assertEquals(ChatService.ApprovalScope.Once, trust.scope)
        assertTrue("an Allow: someone else's chat can't give it", telegramApprovalRefused(trust.approved, fromChatId = -2002L, ownerChatId = ownerId))
        assertFalse(telegramApprovalRefused(trust.approved, fromChatId = ownerId, ownerChatId = ownerId))
        // A long id still fits, and the trust button still leads back to its call.
        val longId = "gemini-1a2b3c4d-mcp__home_assistant__set_climate_temperature_for_zone-0"
        buttons(outsideText = true, id = longId).forEach { (_, data) ->
            assertTrue("$data is ${data.toByteArray().size} bytes", data.toByteArray().size <= 64)
            assertEquals(longId, resolveCallbackToolCallId(data.substringAfter(":").substringAfter(":")))
        }
    }

    @Test
    fun `a whitelisted group alone does not let its members drive the agent`() {
        val owner = 1001L
        val group = -2002L
        val stranger = 3003L
        assertFalse(isTelegramSenderAllowed(stranger, group, setOf(owner, group)))
        assertTrue(isTelegramSenderAllowed(owner, owner, setOf(owner)))
        assertTrue(isTelegramSenderAllowed(owner, group, setOf(owner, group)))
        assertFalse("the owner in a group that is not whitelisted", isTelegramSenderAllowed(owner, group, setOf(owner)))
        assertFalse(isTelegramSenderAllowed(owner, owner, emptySet()))
    }
}
