package me.rerere.rikkahub.service.chat

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.ai.tools.TOOL_SEARCH_NAME
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/** A scheduled run that cannot park is offered only what it may run ("N blocked" fix). */
class UnattendedToolFilterTest {

    private val conv = Uuid.random()
    private fun tool(name: String) = Tool(name = name, description = "", execute = { listOf() })
    private val all = listOf("get_battery_status", "termux_run_command", "tap", TOOL_SEARCH_NAME, "ssh_exec").map(::tool)

    @After fun tearDown() = HeadlessConversations.unmark(conv)

    @Test
    fun `an ordinary or ask-policy run keeps every tool`() {
        HeadlessConversations.mark(conv)
        assertEquals(all.map { it.name }, keepUnattendedRunnable(conv, all).map { it.name })
    }

    @Test
    fun `an unattended-only run sees only runnable tools plus tool_search`() {
        HeadlessConversations.mark(conv)
        HeadlessConversations.markUnattendedOnly(conv)
        assertEquals(
            listOf("get_battery_status", TOOL_SEARCH_NAME),
            keepUnattendedRunnable(conv, all).map { it.name },
        )
    }

    @Test
    fun `a tool approved for this resumed run stays visible`() {
        HeadlessConversations.mark(conv)
        HeadlessConversations.markUnattendedOnly(conv)
        HeadlessConversations.grantTool(conv, "termux_run_command", "{}")
        assertEquals(
            listOf("get_battery_status", "termux_run_command", TOOL_SEARCH_NAME),
            keepUnattendedRunnable(conv, all).map { it.name },
        )
    }

    @Test
    fun `unmark clears the unattended-only flag`() {
        HeadlessConversations.markUnattendedOnly(conv)
        HeadlessConversations.unmark(conv)
        assertEquals(all.size, keepUnattendedRunnable(conv, all).size)
    }
}
