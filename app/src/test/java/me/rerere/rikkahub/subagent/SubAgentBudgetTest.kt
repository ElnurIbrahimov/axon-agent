package me.rerere.rikkahub.subagent

import java.time.ZoneId
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.3.6 - aggregate sub-agent cost control: a daily token budget summed from
 * the ledger, plus bounded admission waiting instead of instant concurrency-cap rejection.
 */
class SubAgentBudgetTest {

    @Test
    fun `the budget decision trips exactly at the cap and can be disabled`() {
        assertTrue(SubAgentBudget.decide(0, 5_000) is SubAgentBudget.Decision.Ok)
        assertTrue(SubAgentBudget.decide(4_999, 5_000) is SubAgentBudget.Decision.Ok)
        assertTrue(SubAgentBudget.decide(5_000, 5_000) is SubAgentBudget.Decision.Exceeded)
        assertTrue(SubAgentBudget.decide(9_000, 5_000) is SubAgentBudget.Decision.Exceeded)
        assertTrue("0 disables the budget", SubAgentBudget.decide(9_000, 0) is SubAgentBudget.Decision.Ok)
        assertEquals(SubAgentDefaults.DAILY_TOKEN_BUDGET, 5_000_000L)
    }

    @Test
    fun `usage is read from ledger metadata and merged without dropping keys`() {
        val metadata = """
            {"label":"research","parent_assistant_id":"asst-1","tokens_in":120,"tokens_out":30}
        """.trimIndent()
        val usage = SubAgentBudget.usageOf(metadata)
        assertEquals(120, usage.inputTokens)
        assertEquals(30, usage.outputTokens)
        assertEquals(150, usage.total)
        assertEquals(SubAgentBudget.Usage(0, 0), SubAgentBudget.usageOf("not json"))
        assertEquals(SubAgentBudget.Usage(0, 0), SubAgentBudget.usageOf(null))

        val merged = SubAgentBudget.metadataWithUsage(metadata, inputTokens = 200, outputTokens = 50)
        assertEquals("research", merged["label"]!!.toString().trim('"'))
        assertEquals(200L, merged["tokens_in"]!!.toString().toLong())
        assertEquals(50L, merged["tokens_out"]!!.toString().toLong())
        // A fresh row with no metadata still gets the token stamp.
        val fresh = SubAgentBudget.metadataWithUsage(null, 1, 2)
        assertEquals(1L, fresh["tokens_in"]!!.toString().toLong())
    }

    @Test
    fun `the budget window is the local day and admission waits are bounded`() {
        // 2026-10-18 00:00 in Asia/Baku (UTC+4) = 1792267200000 ms.
        val now = java.time.Instant.parse("2026-10-18T10:30:00Z").toEpochMilli()
        val start = SubAgentBudget.dayStartMs(now, ZoneId.of("Asia/Baku"))
        assertEquals(1792267200000L, start)
        assertTrue(start <= now)
        assertTrue(now - start < 24L * 60 * 60 * 1000)
        assertTrue(SubAgentDefaults.ADMISSION_WAIT_FOREGROUND_MS >= 60_000L)
        assertTrue(SubAgentDefaults.ADMISSION_WAIT_BACKGROUND_MS <= 10_000L)
        assertFalse("background must not wait as long as foreground",
            SubAgentDefaults.ADMISSION_WAIT_BACKGROUND_MS >= SubAgentDefaults.ADMISSION_WAIT_FOREGROUND_MS)
    }
}
