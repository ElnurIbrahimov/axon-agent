package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.ai.tools.ToolEffect
import me.rerere.rikkahub.data.ai.tools.dispatchedEnvelope
import me.rerere.rikkahub.data.ai.tools.withEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-27 1.4 - the browser tools' headless-screenshot gates and `trackJsonAction` read
 * `success`. D1 restored `success:true` for a dispatched effect, so the `full:true` path streams a
 * screenshot again; an observed contradiction (empty diff) stays a failure and must not.
 *
 * The gate predicate below is copied verbatim from the production call sites so a change to the
 * envelope contract breaks this test before it silently stops streaming screenshots.
 */
class BrowserActuationEnvelopeTest {

    private fun headlessGate(out: JsonObject): Boolean = out["success"]?.toString() == "true"

    @Test
    fun `a dispatched effect passes the headless gate`() {
        val out = buildJsonObject { put("post_click_url", "https://example.com") }
            .withEffect(ToolEffect.DISPATCHED)
        assertEquals("dispatched", out["effect"]!!.jsonPrimitive.content)
        assertTrue(out["success"]!!.jsonPrimitive.boolean)
        assertTrue("full:true must stream the post-action screenshot again", headlessGate(out))
    }

    @Test
    fun `a matching diff verifies and passes the gate`() {
        val out = buildJsonObject { put("post_click_url", "https://example.com") }
            .withEffect(ToolEffect.VERIFIED)
        assertTrue(headlessGate(out))
    }

    @Test
    fun `an unchanged page fails and does not stream a stale screenshot`() {
        // readbackEffect(unchanged = false, requested = true) is FAILED under the D1 table.
        val out = buildJsonObject { put("diff", buildJsonObject { put("unchanged", true) }) }
            .withEffect(ToolEffect.FAILED)
        assertFalse(out["success"]!!.jsonPrimitive.boolean)
        assertFalse(headlessGate(out))
    }

    @Test
    fun `the generic dispatched envelope is a success`() {
        val out = dispatchedEnvelope("post_submit_url" to "https://example.com")
        assertTrue(headlessGate(out))
    }
}
