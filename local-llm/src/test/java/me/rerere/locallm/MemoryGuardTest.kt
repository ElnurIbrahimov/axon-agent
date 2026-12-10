package me.rerere.locallm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryGuardTest {

    @Test fun `model fits comfortably under 70 percent of available memory returns Ok`() {
        val decision = MemoryGuard.decide(modelFileBytes = 1_000_000_000L, availMemBytes = 4_000_000_000L)
        assertEquals(MemoryGuard.Decision.Ok, decision)
    }

    @Test fun `model exactly at 70 percent budget returns Ok`() {
        val decision = MemoryGuard.decide(modelFileBytes = 700_000_000L, availMemBytes = 1_000_000_000L)
        assertEquals(MemoryGuard.Decision.Ok, decision)
    }

    @Test fun `model just over 70 percent budget returns TooLarge with the right numbers`() {
        val decision = MemoryGuard.decide(modelFileBytes = 1_900_000_000L, availMemBytes = 2_400_000_000L)
        assertTrue(decision is MemoryGuard.Decision.TooLarge)
        decision as MemoryGuard.Decision.TooLarge
        assertEquals(1_900_000_000L, decision.modelFileBytes)
        assertEquals(2_400_000_000L, decision.availMemBytes)
        // requiredFreeBytes ≈ 1.9 GB / 0.7 = ~2.71 GB. Must always exceed avail in the
        // TooLarge branch so the UI message reads correctly.
        assertTrue(
            "requiredFreeBytes (${decision.requiredFreeBytes}) must exceed availMemBytes (${decision.availMemBytes})",
            decision.requiredFreeBytes > decision.availMemBytes,
        )
        assertTrue(
            "requiredFreeBytes (${decision.requiredFreeBytes}) must exceed modelFileBytes (${decision.modelFileBytes})",
            decision.requiredFreeBytes > decision.modelFileBytes,
        )
    }

    @Test fun `zero available memory returns TooLarge for any non-zero model`() {
        val decision = MemoryGuard.decide(modelFileBytes = 1L, availMemBytes = 0L)
        assertTrue(decision is MemoryGuard.Decision.TooLarge)
    }

    @Test fun `zero-byte model is always Ok`() {
        val decision = MemoryGuard.decide(modelFileBytes = 0L, availMemBytes = 100L)
        assertEquals(MemoryGuard.Decision.Ok, decision)
    }

    @Test fun `large model on a device with barely enough memory just fits at budget boundary`() {
        // Exact boundary: 3.5 GB model, 5 GB avail → budget = 3.5 GB → fits.
        val avail = 5_000_000_000L
        val model = (avail * 0.7).toLong()  // == 3_500_000_000
        val decision = MemoryGuard.decide(modelFileBytes = model, availMemBytes = avail)
        assertEquals(MemoryGuard.Decision.Ok, decision)
    }

    @Test fun `TooLarge carries the exact model and avail sizes`() {
        val modelBytes = 4_000_000_000L
        val availBytes = 3_000_000_000L
        val decision = MemoryGuard.decide(modelFileBytes = modelBytes, availMemBytes = availBytes)
        assertTrue(decision is MemoryGuard.Decision.TooLarge)
        decision as MemoryGuard.Decision.TooLarge
        assertEquals(modelBytes, decision.modelFileBytes)
        assertEquals(availBytes, decision.availMemBytes)
    }

    @Test fun `requiredFreeBytes lines up with the 1800 MB on a 2105 MB device repro`() {
        // The exact case that surfaced the inverted UI message on 2026-05-09. The user
        // saw "needs 1800 MB but only 2105 MB available" — looked contradictory because
        // the 30% headroom budget was hidden. Required-free should be ~2571 MB so the
        // refusal "need 2571 MB but only 2105 MB" reads consistently.
        val decision = MemoryGuard.decide(
            modelFileBytes = 1_800_000_000L,
            availMemBytes = 2_105_000_000L,
        )
        assertTrue(decision is MemoryGuard.Decision.TooLarge)
        decision as MemoryGuard.Decision.TooLarge
        // 1.8 GB / 0.7 ≈ 2.571 GB; allow ±5 MB tolerance for the rounding.
        val expected = 2_571_000_000L
        val tolerance = 5_000_000L
        assertTrue(
            "requiredFreeBytes ${decision.requiredFreeBytes} should be near $expected (±$tolerance)",
            kotlin.math.abs(decision.requiredFreeBytes - expected) <= tolerance,
        )
    }

    private val gib = 1024L * 1024 * 1024

    @Test fun `a phone reads as the memory it is sold with, not its total floored to whole GiB`() {
        // The system keeps part of the memory for itself: an "8 GB" phone reports 7.3 to 7.6 GiB
        // and a "12 GB" one about 11.2. Floored, those read 7 and 11 and a gate sized for 8 GB
        // refused the phones it was sized for.
        assertEquals(8, MemoryGuard.marketedMemoryGb((7.3 * gib).toLong()))
        assertEquals(8, MemoryGuard.marketedMemoryGb((7.6 * gib).toLong()))
        assertEquals(12, MemoryGuard.marketedMemoryGb((11.2 * gib).toLong()))
        assertEquals("a size reported whole stays itself", 8, MemoryGuard.marketedMemoryGb(8 * gib))
        assertEquals(6, MemoryGuard.marketedMemoryGb((5.5 * gib).toLong()))
        assertEquals("past the sizes phones are sold with it rounds up", 65, MemoryGuard.marketedMemoryGb((64.2 * gib).toLong()))
    }

    @Test fun `an 8 GB phone passes a catalog minimum of 8 GB, however little is free now`() {
        val deviceGb = MemoryGuard.marketedMemoryGb((7.3 * gib).toLong())
        assertEquals(null, MemoryGuard.installWarning(fileBytes = 2_410_000_000L, minMemGb = 8, deviceGb = deviceGb, availMemBytes = 6 * gib))
        // 3 GB free would hold 2.1 GB of file by the free-memory rule: the catalog's minimum decides.
        assertEquals(null, MemoryGuard.installWarning(fileBytes = 2_410_000_000L, minMemGb = 8, deviceGb = deviceGb, availMemBytes = 3 * gib))
    }

    @Test fun `the model loaded now counts as free, since a load gives it back first`() {
        val busy = MemoryGuard.installWarning(fileBytes = 2_800_000_000L, minMemGb = null, deviceGb = 8, availMemBytes = 2 * gib)
        assertTrue(busy is MemoryGuard.InstallWarning.TooLargeNow)
        assertEquals(
            null,
            MemoryGuard.installWarning(fileBytes = 2_800_000_000L, minMemGb = null, deviceGb = 8, availMemBytes = 2 * gib, reclaimableBytes = 2 * gib),
        )
    }

    @Test fun `a model above the phone's size or its free memory asks before it is downloaded`() {
        assertEquals(
            MemoryGuard.InstallWarning.BelowMinimum(minGb = 8, deviceGb = 6),
            MemoryGuard.installWarning(fileBytes = 2_410_000_000L, minMemGb = 8, deviceGb = 6, availMemBytes = 6 * gib),
        )
        val tooBig = MemoryGuard.installWarning(fileBytes = 4_900_000_000L, minMemGb = null, deviceGb = 8, availMemBytes = 3 * gib)
        assertTrue("a file with no minimum is judged by the memory free now: $tooBig", tooBig is MemoryGuard.InstallWarning.TooLargeNow)
        assertEquals(null, MemoryGuard.installWarning(fileBytes = 1_050_000_000L, minMemGb = null, deviceGb = 8, availMemBytes = 3 * gib))
    }
}
