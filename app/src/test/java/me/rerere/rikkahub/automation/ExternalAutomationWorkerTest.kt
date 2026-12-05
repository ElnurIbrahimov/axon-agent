package me.rerere.rikkahub.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R7.12: another app's RUN_TASK ran detached on the app scope, so Android could end the process
 * mid-turn. It is expedited WorkManager work now (promoted to the foreground while it runs).
 */
class ExternalAutomationWorkerTest {

    @Test
    fun `an outside task is queued as expedited work carrying its request`() {
        val request = ExternalAutomationWorker.request("summarise my day", "req-1", "com.example.DONE", "com.example")
        assertTrue(request.workSpec.expedited)
        val input = request.workSpec.input
        assertEquals("summarise my day", input.getString("prompt"))
        assertEquals("req-1", input.getString("request_id"))
        assertEquals("com.example.DONE", input.getString("return_action"))
        assertEquals("com.example", input.getString("return_package"))
    }
}
