package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-27 1.6 - the ssh / shizuku / termux / workspace families all report a process exit
 * status. Before this round they also all reported VERIFIED on a non-zero status, so `success:true`
 * rode next to `exit_code:1`. One helper now owns the mapping for all four; this pins its branches
 * (0, non-zero, timeout, null) and the envelope's success flag.
 */
class ExecFamilyVerdictTest {

    @Test
    fun `exit zero verifies the run`() {
        assertEquals(ToolEffect.VERIFIED, exitCodeEffect(0))
        assertTrue(envelope(exitCodeEffect(0))["success"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `a non-zero exit is a known failure, not an unknown effect`() {
        assertEquals(ToolEffect.FAILED, exitCodeEffect(1))
        assertEquals(ToolEffect.FAILED, exitCodeEffect(255))
        assertFalse(envelope(exitCodeEffect(1))["success"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `a timeout fails even when the transport reports a status`() {
        assertEquals(ToolEffect.FAILED, exitCodeEffect(0, timedOut = true))
        assertEquals(ToolEffect.FAILED, exitCodeEffect(137, timedOut = true))
        assertFalse(envelope(exitCodeEffect(0, timedOut = true))["success"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `a missing status is unknown and still a success`() {
        assertEquals(ToolEffect.UNKNOWN, exitCodeEffect(null))
        assertTrue(
            "the command was dispatched; only the report was lost",
            envelope(exitCodeEffect(null))["success"]!!.jsonPrimitive.boolean,
        )
    }

    private fun envelope(effect: ToolEffect) = dispatchedEnvelope("exit_code" to "1").withEffect(effect)
}
