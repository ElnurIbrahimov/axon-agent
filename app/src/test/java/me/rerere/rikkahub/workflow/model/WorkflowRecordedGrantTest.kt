package me.rerere.rikkahub.workflow.model

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * A recorded workflow's grant lets click/type/launch/scroll steps run unattended. It is minted by
 * the recorder after the owner approves a recording. The model-facing create/update path decoded
 * a `recorded_grant` from the model's JSON (copied from workflow_get, or a SHA-256 computed with a
 * code tool), and the grant's hash ignored loops, conditions, retries and error handling.
 */
class WorkflowRecordedGrantTest {

    private val known = setOf("click_node", "set_text")

    private fun raw(grant: String) = """{"name":"n","trigger":{"type":"manual"},
        "actions":[{"tool":"click_node","args":{"text":"Send"}}],
        "recorded_grant":$grant}"""

    @Test
    fun `a grant in the model's JSON is ignored`() {
        val hash = recordedActionsHash(listOf(WorkflowAction("click_node", buildJsonObject { put("text", JsonPrimitive("Send")) })))
        val parsed = WorkflowJson.parse(raw("""{"tools":["click_node"],"actions_hash":"$hash"}"""), known)
            as WorkflowJson.ParseResult.Ok
        assertNull(parsed.definition.recordedGrant)
    }

    @Test
    fun `a stored definition keeps its grant`() {
        val parsed = WorkflowJson.parse(raw("null"), known) as WorkflowJson.ParseResult.Ok
        val granted = parsed.definition.copy(recordedGrant = RecordedGrant(listOf("click_node"), "abc"))
        assertNotNull(WorkflowJson.parseStored(WorkflowJson.encode(granted))?.recordedGrant)
    }

    @Test
    fun `the grant hash covers loops, conditions, retries and error handling`() {
        val plain = WorkflowAction("click_node", buildJsonObject { put("text", JsonPrimitive("Send")) })
        val base = recordedActionsHash(listOf(plain))
        assertNotEquals(base, recordedActionsHash(listOf(plain.copy(forEach = "{{steps.x.items}}"))))
        assertNotEquals(base, recordedActionsHash(listOf(plain.copy(condition = "{{a}} > 1"))))
        assertNotEquals(base, recordedActionsHash(listOf(plain.copy(retry = 3))))
        assertNotEquals(base, recordedActionsHash(listOf(plain.copy(onError = "continue"))))
    }

    @Test
    fun `a plain recorded action keeps the hash it was granted under`() {
        // Recordings made before this change must stay valid: defaults add nothing to the hash.
        val plain = WorkflowAction("click_node", buildJsonObject { put("text", JsonPrimitive("Send")) })
        assertEquals("a8a9c7a6fa1b3b2b8cbb0d8c8ec3e7c7".length, recordedActionsHash(listOf(plain)).length)
        assertEquals(legacyHash(listOf(plain)), recordedActionsHash(listOf(plain)))
    }

    @Test
    fun `the approval card shows loops, conditions, retries and error handling`() {
        val args = """{"definition":{"name":"n","trigger":{"type":"manual"},"actions":[
            {"tool":"send_sms","args":{"to":"+1","body":"hi"},"for_each":"{{steps.c.items}}",
             "when":"{{steps.c.count}} > 0","retry":2,"on_error":"continue"}]}}"""
        val card = me.rerere.rikkahub.workflow.tools.WorkflowApprovalRenderer.renderPlain("workflow_create", args)
        listOf("{{steps.c.items}}", "{{steps.c.count}} > 0", "retried up to 2", "on error: continue")
            .forEach { org.junit.Assert.assertTrue("card misses '$it':\n$card", card.contains(it)) }
    }

    /** The hash as it was computed before loops and conditions were bound into it. */
    private fun legacyHash(actions: List<WorkflowAction>): String {
        val canonical = actions.joinToString("\u0001") { it.tool + "\u0002" + it.args.toString() }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }
}
