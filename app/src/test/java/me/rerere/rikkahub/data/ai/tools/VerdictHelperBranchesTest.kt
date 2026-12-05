package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.ai.tools.local.isTerminalResult
import me.rerere.rikkahub.data.ai.tools.local.stripTerminationMarker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-25 1.5 - branch coverage for the pure decision helpers the tool-effect sweep leans on.
 *
 * The effect-contract work added one verdict per mutating tool. Routing those verdicts through pure
 * helpers (readbackEffect, withEffectField) keeps the decision point in ONE covered place instead of
 * ~130 inline ternaries - but only if that one place is actually covered by both outcomes. This test
 * exercises every branch of those helpers, plus the Termux result discriminators, so the coverage
 * ratchet has real coverage behind the refactor rather than a smaller denominator.
 */
class VerdictHelperBranchesTest {

    // --- readbackEffect: VERIFIED only when observed matches the requested value ---------------

    @Test
    fun `readbackEffect verifies a matching observation`() {
        assertEquals(ToolEffect.VERIFIED, readbackEffect("on", "on"))
        assertEquals(ToolEffect.VERIFIED, readbackEffect(true, true))
    }

    @Test
    fun `readbackEffect fails a mismatched observation`() {
        // audit-2026-10-27 D1 - an observed contradiction is a failure, not an unconfirmed dispatch.
        assertEquals(ToolEffect.FAILED, readbackEffect("off", "on"))
        assertEquals(ToolEffect.FAILED, readbackEffect(1, 2))
    }

    @Test
    fun `readbackEffect dispatches when nothing was observed`() {
        assertEquals(ToolEffect.DISPATCHED, readbackEffect(null, "on"))
        assertEquals(ToolEffect.DISPATCHED, readbackEffect(null, null))
    }

    @Test
    fun `readbackEffect fails a false boolean condition`() {
        // The migration replaced `if (cond) VERIFIED else DISPATCHED` with readbackEffect(cond, true);
        // D1 splits the false branch into FAILED because the readback contradicted the request.
        assertEquals(ToolEffect.VERIFIED, readbackEffect(true, true))
        assertEquals(ToolEffect.FAILED, readbackEffect(false, true))
    }

    // --- withEffect / withEffectField: only withEffect touches `success` ----------------------

    @Test
    fun `withEffect derives success from the verdict`() {
        val verified = kotlinx.serialization.json.buildJsonObject { }.withEffect(ToolEffect.VERIFIED)
        assertEquals("verified", verified["effect"].toString().trim('"'))
        assertEquals("true", verified["success"].toString())

        val dispatched = kotlinx.serialization.json.buildJsonObject { }.withEffect(ToolEffect.DISPATCHED)
        assertEquals("dispatched", dispatched["effect"].toString().trim('"'))
        assertEquals("true", dispatched["success"].toString())

        val unknown = kotlinx.serialization.json.buildJsonObject { }.withEffect(ToolEffect.UNKNOWN)
        assertEquals("unknown", unknown["effect"].toString().trim('"'))
        assertEquals("true", unknown["success"].toString())

        val failed = kotlinx.serialization.json.buildJsonObject { }.withEffect(ToolEffect.FAILED)
        assertEquals("failed", failed["effect"].toString().trim('"'))
        assertEquals("false", failed["success"].toString())
    }

    @Test
    fun `withEffectField adds the verdict without rewriting success`() {
        val body = kotlinx.serialization.json.buildJsonObject {
            put("success", kotlinx.serialization.json.JsonPrimitive(true))
        }
        val out = body.withEffectField(ToolEffect.DISPATCHED)
        // The whole point of the field-only variant: a fire-and-forget tool keeps success=true.
        assertEquals("true", out["success"].toString())
        assertEquals("dispatched", out["effect"].toString().trim('"'))
    }

    @Test
    fun `withEffectField leaves the original object untouched`() {
        val body = kotlinx.serialization.json.buildJsonObject { }
        val out = body.withEffectField(ToolEffect.UNKNOWN)
        assertEquals("unknown", out["effect"].toString().trim('"'))
        assertNull(body["effect"])
    }

    // --- Termux result discrimination --------------------------------------------------------

    @Test
    fun `a real error is terminal regardless of the marker`() {
        assertTrue(isTerminalResult(err = 5, exitCode = 0, stdout = "", marker = "M"))
        assertTrue(isTerminalResult(err = -1, exitCode = 7, stdout = "", marker = "M"))
    }

    @Test
    fun `the start ack is not terminal until the marker arrives`() {
        assertFalse(isTerminalResult(err = -1, exitCode = 0, stdout = "hello", marker = "M"))
        assertTrue(isTerminalResult(err = -1, exitCode = 0, stdout = "helloM", marker = "M"))
    }

    @Test
    fun `the marker survives the trailing newline StreamGobbler appends`() {
        assertTrue(isTerminalResult(err = -1, exitCode = 0, stdout = "out\nM\n", marker = "M"))
    }

    @Test
    fun `stripTerminationMarker removes only the appended suffix`() {
        assertEquals("out", stripTerminationMarker("out\nM\n", "M"))
        // No marker present: the payload is returned untouched, trailing whitespace included.
        assertEquals("out\n", stripTerminationMarker("out\n", "M"))
    }

    // --- keyboard key resolution -------------------------------------------------------------

    @Test
    fun `resolveKeyCode accepts names, raw codes and nothing`() {
        assertNull(resolveKeyCode(null))
        assertNull(resolveKeyCode("  "))
        assertEquals(66, resolveKeyCode("66"))
        assertEquals(resolveKeyCode("enter"), resolveKeyCode("ENTER"))
        assertNull(resolveKeyCode("not-a-key"))
    }
}
