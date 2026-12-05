package me.rerere.rikkahub.workflow.trigger

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.bootRestoreGate
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowAction
import me.rerere.rikkahub.workflow.model.WorkflowDefinition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Item 10.5 — regex notification filter matching. Covers [NotificationTriggerFamily.regexFind]:
 * valid patterns match via find(), and an uncompilable pattern fails safe (no match, no throw).
 */
class NotificationTriggerMatchTest {

    @Test fun `a notification's title and text reach the run`() = runBlocking {
        bootRestoreGate.complete(Unit)
        val scope = CoroutineScope(SupervisorJob())
        val got = CompletableDeferred<JsonObject>()
        val family = NotificationTriggerFamily(scope)
        val spec = TriggerSpec.NotificationReceived(titleContains = "invoice")
        val wf = WorkflowDefinition(
            id = "wf", name = "wf", trigger = spec,
            actions = listOf(WorkflowAction(tool = "wait", args = JsonObject(emptyMap()))),
        )
        family.sync(listOf(wf), object : TriggerFireCallback {
            override suspend fun onFire(workflowId: String, matchSpec: TriggerSpec) {
                got.completeExceptionally(AssertionError("fired without the notification's details"))
            }
            override suspend fun onFire(workflowId: String, matchSpec: TriggerSpec, payload: JsonObject) {
                got.complete(payload)
            }
        })
        try {
            family.onPosted("com.bank", "Invoice 42", "Due on Friday")
            val payload = withTimeout(5_000) { got.await() }
            assertEquals("Invoice 42", payload["title"]?.jsonPrimitive?.content)
            assertEquals("Due on Friday", payload["text"]?.jsonPrimitive?.content)
            assertEquals("com.bank", payload["package"]?.jsonPrimitive?.content)
        } finally {
            scope.cancel()
        }
    }

    @Test fun `regex matches anywhere in input via find`() {
        assertTrue(NotificationTriggerFamily.regexFind("order #\\d+", "Your order #4271 shipped"))
        assertTrue(NotificationTriggerFamily.regexFind("(?i)alarm", "ALARM going off"))
    }

    @Test fun `regex that does not match returns false`() {
        assertFalse(NotificationTriggerFamily.regexFind("^Alarm", "Reminder: Alarm later"))
        assertFalse(NotificationTriggerFamily.regexFind("\\d{5}", "no digits here"))
    }

    @Test fun `invalid regex fails safe as no match instead of throwing`() {
        // Unbalanced bracket / paren would throw PatternSyntaxException if not guarded.
        assertFalse(NotificationTriggerFamily.regexFind("[unclosed", "anything"))
        assertFalse(NotificationTriggerFamily.regexFind("a(b", "anything"))
    }
}
