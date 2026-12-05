package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.util.encodedImageSize
import me.rerere.rikkahub.data.ai.tools.local.clickNodeTool
import me.rerere.rikkahub.data.ai.tools.local.longPressTool
import me.rerere.rikkahub.data.ai.tools.local.normalizedToPixels
import me.rerere.rikkahub.data.ai.tools.local.setTextTool
import me.rerere.rikkahub.data.ai.tools.local.swipeTool
import me.rerere.rikkahub.data.ai.tools.local.tapTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2 - taps land where the model saw the target, and actions can say what they expect. */
class ScreenPrecisionTest {

    @Test
    fun `a 0-999 position maps to the middle of its cell on any screen`() {
        val (x0, y0) = normalizedToPixels(0.0, 0.0, 1440, 3088)
        assertEquals(0.72, x0, 1e-9)
        assertEquals(1.544, y0, 1e-9)
        val (x, y) = normalizedToPixels(500.0, 250.0, 1440, 3088)
        assertEquals(720.72, x, 0.01)
        assertEquals(773.54, y, 0.01)
        val (edgeX, edgeY) = normalizedToPixels(5000.0, -3.0, 1080, 2400)
        assertTrue(edgeX < 1080 && edgeY > 0)
    }

    @Test
    fun `a phone screenshot reaches the model at half size, and the scale says so`() {
        assertEquals(720 to 1544, encodedImageSize(1440, 3088))
        assertEquals(1080 to 1920, encodedImageSize(1080, 1920))
    }

    private fun properties(schema: InputSchema?): JsonObject = (schema as InputSchema.Obj).properties

    @Test
    fun `the actuation tools declare expect, and taps take grid positions`() {
        listOf(tapTool(), longPressTool(), clickNodeTool(), setTextTool(), swipeTool()).forEach { tool ->
            val props = properties(tool.parameters())
            assertTrue("${tool.name} declares expect", "expect" in props)
            assertTrue("text_present" in props.getValue("expect").jsonObject.getValue("properties").jsonObject)
        }
        assertTrue("nx" in properties(tapTool().parameters()) && "ny" in properties(tapTool().parameters()))
        assertTrue("nx" in properties(longPressTool().parameters()))
        assertEquals(ToolExpect(textPresent = "Sent"), expectOf(kotlinx.serialization.json.Json.parseToJsonElement("""{"expect":{"text_present":"Sent"}}""")))
    }
}
