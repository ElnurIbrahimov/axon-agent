package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA round C - context meter contract: threshold levels, unknown-window fallback,
 * token formatting, and the window-relative size-dialog predicate.
 */
class ContextUsageTest {

    @Test
    fun `no measurement yields null`() {
        assertNull(ContextUsage.compute(null, 100_000))
        assertNull(ContextUsage.compute(0, 100_000))
        assertNull(ContextUsage.compute(-5, 100_000))
    }

    @Test
    fun `unknown window yields tokens-only ok state`() {
        val s = ContextUsage.compute(12_345, null)!!
        assertEquals(12_345, s.usedTokens)
        assertNull(s.windowTokens)
        assertEquals(0, s.percent)
        assertEquals(ContextUsageLevel.OK, s.level)
    }

    @Test
    fun `levels follow percent thresholds`() {
        assertEquals(ContextUsageLevel.OK, ContextUsage.compute(59_000, 100_000)!!.level)
        assertEquals(ContextUsageLevel.WARN, ContextUsage.compute(60_000, 100_000)!!.level)
        assertEquals(ContextUsageLevel.WARN, ContextUsage.compute(84_999, 100_000)!!.level)
        assertEquals(ContextUsageLevel.DANGER, ContextUsage.compute(85_000, 100_000)!!.level)
    }

    @Test
    fun `custom danger threshold from auto compaction settings`() {
        val s = ContextUsage.compute(80_000, 100_000, warnPercent = 60, dangerPercent = 80)!!
        assertEquals(ContextUsageLevel.DANGER, s.level)
        assertEquals(80, s.percent)
    }

    @Test
    fun `warn percent is clamped below danger`() {
        val s = ContextUsage.compute(50_000, 100_000, warnPercent = 90, dangerPercent = 80)!!
        assertEquals(ContextUsageLevel.OK, s.level)
        val s2 = ContextUsage.compute(79_000, 100_000, warnPercent = 90, dangerPercent = 80)!!
        assertEquals(ContextUsageLevel.WARN, s2.level)
    }

    @Test
    fun `percent truncates`() {
        assertEquals(42, ContextUsage.compute(42_999, 100_000)!!.percent)
    }

    @Test
    fun `format tokens groups by three`() {
        assertEquals("999", ContextUsage.formatTokens(999))
        assertEquals("1,000", ContextUsage.formatTokens(1000))
        assertEquals("128,000", ContextUsage.formatTokens(128000))
        assertEquals("1,234,567", ContextUsage.formatTokens(1234567))
    }

    @Test
    fun `window threshold uses legacy value only when window unknown`() {
        assertTrue(ContextUsage.exceedsWindowThreshold(300_001, null, 300_000))
        assertFalse(ContextUsage.exceedsWindowThreshold(300_000, null, 300_000))
        assertTrue(ContextUsage.exceedsWindowThreshold(90_000, 100_000, 300_000))
        assertFalse(ContextUsage.exceedsWindowThreshold(89_000, 100_000, 300_000))
    }
}
