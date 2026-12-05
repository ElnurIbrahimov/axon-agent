package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.TOOL_OUTPUT_RETENTION_MS
import me.rerere.rikkahub.shouldRetireToolOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 4.2 pins: spilled tool outputs retire by AGE (not at every launch — persisted
 * messages reference `/tool_outputs/<id>.txt` in their text), and each spill file is
 * byte-capped so one runaway tool cannot fill the disk.
 */
class ToolOutputSpillTest {

    private val now = 1_800_000_000_000L

    @Test
    fun `recent spill files are kept`() {
        assertFalse(shouldRetireToolOutput(now - 29L * 24 * 60 * 60 * 1000, now))
    }

    @Test
    fun `spill files older than the retention window retire`() {
        assertTrue(shouldRetireToolOutput(now - TOOL_OUTPUT_RETENTION_MS - 1, now))
    }

    @Test
    fun `text within the cap is unchanged`() {
        val small = "hello world"
        assertEquals(small, capSpillText(small, 1024))
    }

    @Test
    fun `oversized text is capped with an explicit marker`() {
        val big = "a".repeat(4096)
        val capped = capSpillText(big, 1024)
        assertTrue(capped.startsWith("a"))
        assertTrue(capped.contains("[truncated: 3072 bytes dropped]"))
        assertTrue(capped.toByteArray(Charsets.UTF_8).size <= 1024 + 64)
    }

    @Test
    fun `multi-byte characters are counted by bytes not chars`() {
        // Each 'ё' is 2 UTF-8 bytes: 100 copies = 200 bytes; a 101-byte cap keeps 50 chars.
        val text = "ё".repeat(100)
        val capped = capSpillText(text, 101)
        assertTrue(capped.contains("[truncated:"))
        val kept = capped.substringBefore("\n[truncated:")
        assertTrue(kept.toByteArray(Charsets.UTF_8).size <= 101)
    }

    @Test
    fun `in-band truncation keeps head and tail and marks the omitted middle`() {
        // Ten-lens 03-P2 envelope; SOTA 6.4 - the tail carries errors and final
        // summaries, so both ends survive instead of head-only.
        // audit-2026-10-23 3.2 - the budget is UTF-8 bytes now (ASCII here, so 1:1).
        val text = "h".repeat(35_000) + "[FINAL SUMMARY]" + "t".repeat(4_000)
        val bounded = truncateToolOutputInBand(text, maxBytes = 32_000)
        assertTrue(bounded.startsWith("h".repeat(1000)))
        assertTrue(bounded.contains("[FINAL SUMMARY]"))
        assertTrue(bounded.endsWith("t".repeat(1000)))
        assertTrue(bounded.contains("bytes omitted (UTF-8); head + tail kept"))
        assertTrue(bounded.length < text.length)
        assertEquals("short", truncateToolOutputInBand("short", maxBytes = 32_000))
    }

    @Test
    fun `the loop bounds shell-less output in-band instead of skipping the cap`() {
        val src = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")
        // audit-2026-10-23 3.2b - the in-band truncation now takes the CALL's allowance from the
        // step budget, so the request total is bounded rather than each call independently.
        assertTrue(src.contains("truncateToolOutputInBand(fullText, maxBytes = allowanceBytes)"))
        // audit-2026-10-23 3.2 - the gate is measured in UTF-8 bytes, not Kotlin Chars:
        // a char count made the same cap ~4x larger for CJK text.
        assertTrue(src.contains("if (totalBytes <= allowanceBytes) return output"))
        assertTrue(src.contains("val totalBytes = textParts.sumOf { utf8Length(it.text) }"))
    }

    @Test
    fun `spill file names are sanitized so a model id cannot shape a path`() {
        // Ten-lens 03-P3 - the toolCallId is model-supplied; raw interpolation used to let
        // "../" or separators escape the tool_outputs directory.
        val src = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("val safeId = toolCallId"))
        assertTrue(src.contains("if (c.isLetterOrDigit() || c == '-' || c == '_') c else '_'"))
        assertFalse(src.contains("val fileName = \"\${toolCallId}.txt\""))
    }
}
