package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.DenialSource
import me.rerere.ai.ui.ToolApprovalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The model hears why a call did not run - only the owner's own denial says "denied by user". */
class DenialWordingTest {

    private fun fields(envelope: String) = Json.parseToJsonElement(envelope).jsonObject

    @Test
    fun `the owner's denial keeps its exact wording`() {
        assertEquals(
            """{"error":"Tool execution denied by user. Reason: not now"}""",
            deniedToolEnvelope(ToolApprovalState.Denied("not now")),
        )
        assertEquals(
            """{"error":"Tool execution denied by user. Reason: No reason provided"}""",
            deniedToolEnvelope(ToolApprovalState.Denied("")),
        )
    }

    @Test
    fun `no other source claims the user denied it`() {
        DenialSource.entries.filter { it != DenialSource.USER }.forEach { source ->
            val envelope = deniedToolEnvelope(ToolApprovalState.Denied("why", source))
            assertFalse("$source: $envelope", envelope.contains("denied by user"))
            val obj = fields(envelope)
            assertEquals("why", obj["detail"]!!.jsonPrimitive.content)
            assertTrue(obj["recovery"]!!.jsonPrimitive.content.isNotBlank())
        }
    }

    @Test
    fun `a cut-off call tells the model to re-issue it smaller`() {
        val obj = fields(deniedToolEnvelope(ToolApprovalState.Denied("cut", DenialSource.TRUNCATED)))
        assertEquals("not_executed_reply_cut_off", obj["error"]!!.jsonPrimitive.content)
        assertTrue(obj["recovery"]!!.jsonPrimitive.content.contains("smaller"))
    }

    @Test
    fun `a safety-floor block says never to retry a variant`() {
        val obj = fields(deniedToolEnvelope(ToolApprovalState.Denied("rm -rf /", DenialSource.SAFETY_FLOOR)))
        assertEquals("blocked_by_safety_floor", obj["error"]!!.jsonPrimitive.content)
        assertTrue(obj["recovery"]!!.jsonPrimitive.content.contains("variant"))
    }
}
