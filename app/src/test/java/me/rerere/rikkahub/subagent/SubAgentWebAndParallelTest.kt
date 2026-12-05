package me.rerere.rikkahub.subagent

import kotlin.uuid.Uuid
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.service.chat.keepUnattendedRunnable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sub-agents were sold as researchers but could not read a page: their unattended tool set
 * hid web_fetch. A child now inherits the read-only web tools its live parent chat runs without
 * asking - and nothing else.
 */
class SubAgentWebAndParallelTest {

    private fun tool(name: String) = Tool(name = name, description = "", execute = { emptyList() })

    @Test
    fun `only the read-only web tools can be inherited`() {
        val conv = Uuid.random()
        try {
            HeadlessConversations.inheritTools(conv, setOf("web_fetch", "send_sms", "termux_run_command"))
            assertEquals(setOf("web_fetch"), HeadlessConversations.inheritedToolNames(conv))
        } finally {
            HeadlessConversations.unmark(conv)
        }
        assertTrue(HeadlessConversations.inheritedToolNames(conv).isEmpty())
    }

    @Test
    fun `a default-narrow child keeps an inherited web tool and drops the rest`() {
        val conv = Uuid.random()
        SubAgentToolScopes.setDefaultNarrow(conv)
        HeadlessConversations.inheritTools(conv, setOf("web_fetch"))
        try {
            val kept = SubAgentToolScopes.filter(conv, listOf(tool("web_fetch"), tool("web_extract"), tool("send_sms")))
            assertEquals(listOf("web_fetch"), kept.map { it.name })
        } finally {
            SubAgentToolScopes.remove(conv)
            HeadlessConversations.unmark(conv)
        }
    }

    @Test
    fun `an unattended-only child sees its inherited web tool`() {
        val conv = Uuid.random()
        HeadlessConversations.mark(conv)
        HeadlessConversations.markUnattendedOnly(conv)
        try {
            assertFalse("not inherited yet", keepUnattendedRunnable(conv, listOf(tool("web_fetch"))).any { it.name == "web_fetch" })
            HeadlessConversations.inheritTools(conv, setOf("web_fetch"))
            assertTrue(keepUnattendedRunnable(conv, listOf(tool("web_fetch"))).any { it.name == "web_fetch" })
        } finally {
            HeadlessConversations.unmark(conv)
        }
    }

}
