package me.rerere.rikkahub.data.ai.local

import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Test

/** The one tool set a chat on the phone shows its model. */
class LocalToolSetTest {

    private fun tool(name: String, descriptionChars: Int) = Tool(
        name = name,
        description = "d".repeat(descriptionChars),
        execute = { listOf(UIMessagePart.Text("ok")) },
    )

    private val notes = tool("take_note", 300)
    private val slides = tool("make_slides", 900)
    private val time = tool("get_time_info", 100)
    private val fetch = tool("web_fetch", 900)
    private val full = listOf(notes, slides, time, fetch)
    private val core = setOf("get_time_info", "web_fetch")

    @Test
    fun `everything fits a big budget, in the assistant's order`() {
        assertEquals(full.map { it.name }, rankLocalTools(full, reserved = emptySet(), first = emptySet(), core = core, budgetChars = 100_000))
    }

    @Test
    fun `past the budget the everyday tools stay before the rest`() {
        val budget = declarationChars(time) + declarationChars(fetch) + declarationChars(notes)

        assertEquals(
            listOf("take_note", "get_time_info", "web_fetch"),
            rankLocalTools(full, reserved = emptySet(), first = emptySet(), core = core, budgetChars = budget),
        )
    }

    @Test
    fun `a tool the chat already used comes first`() {
        val budget = declarationChars(slides) + declarationChars(time)

        assertEquals(
            listOf("make_slides", "get_time_info"),
            rankLocalTools(full, reserved = emptySet(), first = setOf("make_slides"), core = core, budgetChars = budget),
        )
    }

    @Test
    fun `a big tool that does not fit leaves the room to smaller ones`() {
        val budget = declarationChars(time) + declarationChars(notes)

        assertEquals(
            listOf("take_note", "get_time_info"),
            rankLocalTools(full, reserved = emptySet(), first = emptySet(), core = core, budgetChars = budget),
        )
    }

    @Test
    fun `reserved tools stay whatever the budget, and count first`() {
        val memory = tool("memory_tool", 2_400)
        val search = tool("memory_search", 1_200)
        val withMemory = listOf(memory, search) + full

        // A budget too small for even one memory tool: they stay anyway, and nothing else fits.
        assertEquals(
            listOf("memory_tool", "memory_search"),
            rankLocalTools(withMemory, reserved = LOCAL_MEMORY_TOOLS, first = emptySet(), core = core, budgetChars = 1_000),
        )
        // The floor stays too; what is left of the budget goes to the rest by rank.
        val budget = declarationChars(memory) + declarationChars(search) + declarationChars(time) + declarationChars(fetch)
        assertEquals(
            listOf("memory_tool", "memory_search", "get_time_info", "web_fetch"),
            rankLocalTools(withMemory, reserved = LOCAL_MEMORY_TOOLS + LOCAL_TOOL_FLOOR, first = emptySet(), core = core, budgetChars = budget),
        )
    }
}
