package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertTrue
import org.junit.Test

class RingerModeToolTest {

    // Success paths require AudioManager — instrumented test required.

    @Test(expected = IllegalStateException::class)
    fun `set_ringer_mode throws when mode is missing`() {
        // Tool calls error("mode is required") -> IllegalStateException
        val tool = setRingerModeTool(NULL_CONTEXT)
        execTool(tool, """{}""")
    }

    @Test
    fun `set_ringer_mode returns error envelope for unknown mode`() {
        // Name validation runs before any Context call beyond the shared wake probe.
        val tool = setRingerModeTool(NULL_CONTEXT)
        val result = execTool(tool, """{"mode":"airplane"}""")
        assertTrue(
            "expected unknown-mode error, got: $result",
            result.contains("\"error\"") && result.contains("unknown mode")
        )
    }
}
