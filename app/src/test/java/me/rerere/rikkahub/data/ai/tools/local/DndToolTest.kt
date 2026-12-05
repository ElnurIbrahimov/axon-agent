package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertTrue
import org.junit.Test

class DndToolTest {

    // Success paths require NotificationManager — instrumented test required.

    @Test(expected = IllegalStateException::class)
    fun `set_dnd throws when mode is missing`() {
        // Tool calls error("mode is required") -> IllegalStateException
        val tool = setDndTool(NULL_CONTEXT)
        execTool(tool, """{}""")
    }

    @Test
    fun `set_dnd returns error envelope for unknown mode`() {
        // Name validation runs before any Context call beyond the shared wake probe.
        val tool = setDndTool(NULL_CONTEXT)
        val result = execTool(tool, """{"mode":"party"}""")
        assertTrue(
            "expected unknown-mode error, got: $result",
            result.contains("\"error\"") && result.contains("unknown mode")
        )
    }
}
