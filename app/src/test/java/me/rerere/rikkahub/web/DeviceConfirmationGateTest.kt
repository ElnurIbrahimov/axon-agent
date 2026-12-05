package me.rerere.rikkahub.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P0.6.4 - phone-side confirmation for destructive web actions.
 *
 * The gate is the security core: an id is pending until the phone's notification action
 * approves/denies it, approval is single-use, and everything expires after two minutes.
 */
class DeviceConfirmationGateTest {

    private var clock = 1_000L
    private val gate = DeviceConfirmationGate(now = { clock })

    @Test
    fun `a request starts pending and ids are unique`() {
        val first = gate.request("Delete file", "file #1")
        val second = gate.request("Delete conversation", "title")
        assertNotEquals(first, second)
        assertEquals(DeviceConfirmationState.PENDING, gate.state(first))
        assertEquals(listOf(first, second), gate.pendingIds())
    }

    @Test
    fun `approval is single-use and unknown ids fail closed`() {
        val id = gate.request("Delete file", "file #1")
        assertFalse("pending is not usable", gate.take(id, gate.bindingOf("Delete file", "file #1")))
        assertTrue(gate.approve(id))
        assertEquals(DeviceConfirmationState.APPROVED, gate.state(id))
        assertTrue("first take consumes the approval", gate.take(id, gate.bindingOf("Delete file", "file #1")))
        assertFalse("approval cannot be replayed", gate.take(id, gate.bindingOf("Delete file", "file #1")))
        assertEquals(DeviceConfirmationState.UNKNOWN, gate.state(id))
        assertFalse(gate.take("never-requested", "x|y"))
        assertFalse(gate.approve("never-requested"))
    }

    @Test
    fun `denial is final and cannot be taken`() {
        val id = gate.request("Delete conversation", "My chat")
        assertTrue(gate.deny(id))
        assertEquals(DeviceConfirmationState.DENIED, gate.state(id))
        assertFalse(gate.take(id, gate.bindingOf("Delete conversation", "My chat")))
        assertFalse("approve after deny is a no-op", gate.approve(id))
    }

    @Test
    fun `confirmations expire after two minutes`() {
        val id = gate.request("Delete file", "file #1")
        clock += 2L * 60_000L + 1
        assertEquals(DeviceConfirmationState.UNKNOWN, gate.state(id))
        assertFalse(gate.approve(id))
        assertTrue(gate.pendingIds().isEmpty())
    }

    @Test
    fun `pending requests are bounded`() {
        repeat(15) { gate.request("Delete file", "file #$it") }
        assertEquals(10, gate.pendingIds().size)
        // The newest requests survive.
        assertTrue(gate.pendingIds().isNotEmpty())
    }

    @Test
    fun `an approval cannot be spent on a different route`() {
        // audit-2026-10-25 0.10 - approving "Delete file #1" used to unlock ANY guarded route for
        // the rest of the TTL, because take() only checked that *something* had been approved.
        val id = gate.request("Delete file", "file #1")
        gate.approve(id)
        assertFalse(
            "the same id must not authorize a different action",
            gate.take(id, gate.bindingOf("Delete conversation", "My chat")),
        )

        val second = gate.request("Delete file", "file #1")
        gate.approve(second)
        assertTrue(
            "the id it was actually issued for still works",
            gate.take(second, gate.bindingOf("Delete file", "file #1")),
        )
    }

    @Test
    fun `a mismatched take burns the approval`() {
        val id = gate.request("Delete file", "file #1")
        gate.approve(id)
        assertFalse(gate.take(id, gate.bindingOf("Delete file", "file #2")))
        // The id was consumed by the mismatch, so the real caller cannot try again with it.
        assertFalse(gate.take(id, gate.bindingOf("Delete file", "file #1")))
    }

    @Test
    fun `a detail longer than the stored limit can still be approved`() {
        val detail = "termux_run_command #a1b2c3: " + "x".repeat(200)
        val id = gate.request("Approve tool from the web", detail)
        gate.approve(id)
        assertTrue(gate.take(id, gate.bindingOf("Approve tool from the web", detail)))
    }

    @Test
    fun `an approval for one conversation cannot delete another with the same title`() {
        // R8.3: the binding was the shown title, so one tap deleted any chat called "Notes".
        val id = gate.request("Delete conversation", "Notes", key = "conv-a")
        gate.approve(id)
        assertFalse(gate.take(id, gate.bindingOf("Delete conversation", "Notes", key = "conv-b")))
        val again = gate.request("Delete conversation", "Notes", key = "conv-a")
        gate.approve(again)
        assertTrue(gate.take(again, gate.bindingOf("Delete conversation", "Notes", key = "conv-a")))
    }
}
