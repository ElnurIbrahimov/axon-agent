package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** U2 - a tap on the 0-999 grid lands (and is checked) where a pixel tap would. */
class TapPointTest {

    private fun obj(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `pixel and grid taps resolve to screen pixels`() {
        assertEquals(540 to 1200, tapPoint(obj("""{"x":540,"y":1200}"""), 1080, 2400))
        assertEquals(540 to 1201, tapPoint(obj("""{"nx":500,"ny":500}"""), 1080, 2400))
        assertNull(tapPoint(obj("""{"x":5}"""), 1080, 2400))
        assertNull(tapPoint(obj("""{"nx":500,"ny":500}"""), 0, 0))
    }
}
