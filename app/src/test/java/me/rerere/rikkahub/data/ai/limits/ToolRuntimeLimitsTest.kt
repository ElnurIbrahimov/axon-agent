package me.rerere.rikkahub.data.ai.limits

import org.junit.Assert.assertEquals
import org.junit.Test

class ToolRuntimeLimitsTest {

    @Test
    fun `conversation override wins over the global value and clears back`() {
        val global = ToolRuntimeLimits.maxToolSteps
        try {
            ToolRuntimeLimits.setConversationMaxToolSteps("conv-1", 7)
            assertEquals(7, ToolRuntimeLimits.effectiveMaxToolSteps("conv-1"))
            assertEquals(global, ToolRuntimeLimits.effectiveMaxToolSteps("conv-2"))
            assertEquals(global, ToolRuntimeLimits.effectiveMaxToolSteps(null))
            ToolRuntimeLimits.clearConversationMaxToolSteps("conv-1")
            assertEquals(global, ToolRuntimeLimits.effectiveMaxToolSteps("conv-1"))
        } finally {
            ToolRuntimeLimits.clearConversationMaxToolSteps("conv-1")
        }
    }

    @Test
    fun `override values below one are clamped`() {
        try {
            ToolRuntimeLimits.setConversationMaxToolSteps("conv-clamp", 0)
            assertEquals(1, ToolRuntimeLimits.effectiveMaxToolSteps("conv-clamp"))
        } finally {
            ToolRuntimeLimits.clearConversationMaxToolSteps("conv-clamp")
        }
    }
}
