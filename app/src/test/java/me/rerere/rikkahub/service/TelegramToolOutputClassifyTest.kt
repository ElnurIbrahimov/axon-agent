package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit-2026-10-27 1.4 - `classifyToolOutput` had no test, and the envelope contract it read was
 * wrong: `success:false` meant "unconfirmed", so a dispatched SMS rendered as "❌ failed" in
 * Telegram. D1 makes `success` honest; this pins every verdict the tools can emit.
 */
class TelegramToolOutputClassifyTest {

    @Test
    fun `verified renders as success with no caveat`() {
        val (emoji, text) = classifyToolOutput(
            executed = true,
            raw = """{"effect":"verified","success":true}""",
        )
        assertEquals("✅", emoji)
        assertEquals("ok", text)
    }

    @Test
    fun `dispatched renders as success with an unconfirmed caveat`() {
        val (emoji, text) = classifyToolOutput(
            executed = true,
            raw = """{"effect":"dispatched","success":true,"stream":"music"}""",
        )
        assertEquals("✅", emoji)
        assertEquals("ok · unconfirmed", text)
    }

    @Test
    fun `unknown renders as success without pretending it was unconfirmed`() {
        val (emoji, text) = classifyToolOutput(
            executed = true,
            raw = """{"effect":"unknown","success":true}""",
        )
        assertEquals("✅", emoji)
        assertEquals("ok", text)
    }

    @Test
    fun `failed renders as a failure`() {
        val (emoji, text) = classifyToolOutput(
            executed = true,
            raw = """{"effect":"failed","success":false}""",
        )
        assertEquals("❌", emoji)
        assertEquals("failed", text)
    }

    @Test
    fun `an error envelope wins over the verdict`() {
        val (emoji, text) = classifyToolOutput(
            executed = true,
            raw = """{"error":"selector_not_found","effect":"dispatched"}""",
        )
        assertEquals("❌", emoji)
        assertTrue(text.contains("selector_not_found"))
    }

    @Test
    fun `a running or blank call is not a verdict`() {
        val running = classifyToolOutput(executed = false, raw = "")
        assertEquals("🔄", running.first)
        assertEquals("running", running.second)

        val blank = classifyToolOutput(executed = true, raw = "")
        assertEquals("✅", blank.first)
        assertEquals("", blank.second)
        assertFalse(blank.second.contains("unconfirmed"))
    }
}
