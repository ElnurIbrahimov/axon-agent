package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.rikkahub.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * audit-2026-10-25 1.3 - every branch of the verdict badge mapping.
 *
 * The rule is deliberately asymmetric: a verified tool is silent, and only the weaker states get a
 * label. Getting that backwards would decorate the 116 tools that actually prove their effect while
 * hiding the ones that cannot - so the mapping is pinned here rather than left to the composable.
 */
class ToolEffectBadgeTest {

    private fun output(vararg pairs: Pair<String, String>) =
        buildJsonObject { pairs.forEach { (k, v) -> put(k, JsonPrimitive(v)) } }

    @Test
    fun `verified tools get no badge`() {
        assertNull(effectBadgeFor(output("effect" to "verified")))
    }

    @Test
    fun `a dispatched tool is labelled`() {
        assertEquals(R.string.effect_dispatched, effectBadgeFor(output("effect" to "dispatched")))
    }

    @Test
    fun `an unknown tool is labelled`() {
        assertEquals(R.string.effect_unknown, effectBadgeFor(output("effect" to "unknown")))
    }

    @Test
    fun `a failed tool is labelled`() {
        assertEquals(R.string.effect_failed, effectBadgeFor(output("effect" to "failed")))
    }

    @Test
    fun `output without a verdict is not badged`() {
        assertNull(effectBadgeFor(output("success" to "true")))
        assertNull(effectBadgeFor(JsonNull))
        assertNull(effectBadgeFor(null))
    }

    @Test
    fun `a non-string or unrecognised verdict is ignored rather than displayed`() {
        assertNull(effectBadgeFor(buildJsonObject { put("effect", kotlinx.serialization.json.JsonPrimitive(3)) }))
        assertNull(effectBadgeFor(output("effect" to "something-new")))
    }
}
