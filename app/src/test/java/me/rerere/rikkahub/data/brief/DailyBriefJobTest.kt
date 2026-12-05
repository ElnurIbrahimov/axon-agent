package me.rerere.rikkahub.data.brief

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Brief round — pure-JVM coverage for the Daily brief preset builder: stable identity,
 * clamped cron string, and the prompt contract (city vs memory-search fallback).
 */
class DailyBriefJobTest {

    @Test
    fun `job uses the stable id and pins the delivery contract`() {
        val job = DailyBriefJob.build("a1", 8, 30, null, 1_000L, "Daily brief")
        assertEquals(DailyBriefJob.JOB_ID, job.id)
        assertEquals("Daily brief", job.name)
        assertEquals("a1", job.assistantId)
        assertEquals("llm", job.mode)
        assertEquals("cron", job.scheduleType)
        assertEquals("skip", job.catchup)
        assertEquals("brief", job.tags)
        assertEquals("30 8 * * *", job.cronExpression)
        assertTrue(job.enabled)
    }

    @Test
    fun `cron string clamps out-of-range time`() {
        val job = DailyBriefJob.build("a1", 25, 99, null, 1_000L, "Daily brief")
        assertEquals("59 23 * * *", job.cronExpression)
        val negative = DailyBriefJob.build("a1", -3, -9, null, 1_000L, "Daily brief")
        assertEquals("0 0 * * *", negative.cronExpression)
    }

    @Test
    fun `prompt embeds the city when given`() {
        val prompt = DailyBriefJob.prompt("Baku")
        assertTrue(prompt.contains("get_weather with location=\"Baku\""))
        assertFalse(prompt.contains("memory_search"))
        assertTrue(prompt.contains("calendar_query"))
        assertTrue(prompt.contains("get_job_history"))
    }

    @Test
    fun `prompt falls back to memory search without a city`() {
        val prompt = DailyBriefJob.prompt(null)
        assertTrue(prompt.contains("memory_search"))
        assertFalse(prompt.contains("get_weather with location="))
        // Blank / whitespace city behaves like no city.
        assertTrue(DailyBriefJob.prompt("   ").contains("memory_search"))
    }

    @Test
    fun `city is sanitized before embedding`() {
        val prompt = DailyBriefJob.prompt("Ba\"ku\nCity")
        assertTrue(prompt.contains("location=\"Baku City\""))
    }
}
