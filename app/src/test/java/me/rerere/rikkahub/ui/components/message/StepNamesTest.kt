package me.rerere.rikkahub.ui.components.message

import me.rerere.rikkahub.ui.components.message.tools.humanToolName
import org.junit.Assert.assertEquals
import org.junit.Test

/** The steps line names tools the way their rows do ("Web search"), not by their internal ids. */
class StepNamesTest {

    @Test
    fun `internal tool ids read as words`() {
        assertEquals("List jobs", humanToolName("list_jobs"))
        assertEquals("Web search", humanToolName("search_web"))
        assertEquals("Read file", humanToolName("mcp__files__read_file"))
        assertEquals("Termux exec", humanToolName("termux-exec"))
    }
}
