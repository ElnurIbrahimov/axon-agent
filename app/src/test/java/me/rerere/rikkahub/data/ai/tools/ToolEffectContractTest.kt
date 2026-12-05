package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-27 D1 - `effect` and `success` answer two different questions.
 *
 * `effect` answers "how well do we know it happened"; `success` answers "did the tool do what it
 * was asked". The old envelope derived one from the other (`success = effect == VERIFIED`), which
 * is why the same round produced a false success (`success:true` with `exit_code:1`) and a false
 * failure (`success:false` for an SMS that left the phone). This pins the truth table:
 *
 * | observation                              | effect     | success |
 * |------------------------------------------|------------|---------|
 * | read back and matches                    | verified   | true    |
 * | read back and contradicts                | failed     | false   |
 * | accepted, could not observe              | dispatched | true    |
 * | no way to tell                           | unknown    | true    |
 * | known failure (non-zero exit, envelope)  | failed     | false   |
 */
class ToolEffectContractTest {

    @Test
    fun `a matching readback is verified`() {
        assertEquals(ToolEffect.VERIFIED, readbackEffect(observed = 7, requested = 7))
        assertEquals(ToolEffect.VERIFIED, readbackEffect(observed = "on", requested = "on"))
    }

    @Test
    fun `a contradicting readback is failed, not merely dispatched`() {
        // The platform kept the old value: the write did NOT do what it was asked.
        assertEquals(ToolEffect.FAILED, readbackEffect(observed = 3, requested = 7))
        assertEquals(ToolEffect.FAILED, readbackEffect(observed = false, requested = true))
    }

    @Test
    fun `an unreadable state is dispatched and still a success`() {
        // No observation means no verdict - but the command was accepted, so the tool did its job.
        assertEquals(ToolEffect.DISPATCHED, readbackEffect(observed = null, requested = 7))
        val envelope = dispatchedEnvelope("stream" to "music")
        assertTrue(
            "a dispatched effect did the work; success must stay true",
            envelope["success"]!!.jsonPrimitive.boolean,
        )
    }

    @Test
    fun `known process failures verify as failed`() {
        assertEquals(ToolEffect.VERIFIED, exitCodeEffect(0))
        assertEquals(ToolEffect.FAILED, exitCodeEffect(1))
        assertEquals(ToolEffect.FAILED, exitCodeEffect(0, timedOut = true))
        assertEquals(ToolEffect.UNKNOWN, exitCodeEffect(null))
    }

    @Test
    fun `the envelope carries effect and a success flag that agree with the table`() {
        val verified = dispatchedEnvelope("stream" to "music").withEffect(ToolEffect.VERIFIED)
        assertEquals("verified", verified["effect"]?.jsonPrimitive?.content)
        assertTrue(verified["success"]!!.jsonPrimitive.boolean)

        val dispatched = dispatchedEnvelope("stream" to "music")
        assertEquals("dispatched", dispatched["effect"]?.jsonPrimitive?.content)
        assertTrue(dispatched["success"]!!.jsonPrimitive.boolean)

        val unknown = dispatchedEnvelope("stream" to "music").withEffect(ToolEffect.UNKNOWN)
        assertEquals("unknown", unknown["effect"]?.jsonPrimitive?.content)
        assertTrue(unknown["success"]!!.jsonPrimitive.boolean)

        val failed = dispatchedEnvelope("stream" to "music").withEffect(ToolEffect.FAILED)
        assertEquals("failed", failed["effect"]?.jsonPrimitive?.content)
        assertFalse(failed["success"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `an explicit ok can override the default without changing the verdict`() {
        // Batch tools publish a COUNT in success; the verdict rides beside it via withEffectField.
        val out = dispatchedEnvelope("count" to "3").withEffect(ToolEffect.DISPATCHED, ok = true)
        assertEquals("dispatched", out["effect"]?.jsonPrimitive?.content)
        assertTrue(out["success"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `the envelope keeps the tool's own fields`() {
        val obj = dispatchedEnvelope("stream" to "ring", "percent" to "40")
        assertEquals("ring", obj["stream"]?.jsonPrimitive?.content)
        assertEquals("40", obj["percent"]?.jsonPrimitive?.content)
        assertTrue(obj.jsonObject.isNotEmpty())
    }
}
