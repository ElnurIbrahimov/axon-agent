package me.rerere.rikkahub.data.commitments

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Truth table for the commitment extractor contract: parsing, bounds, due-date sanity
 * (fixed clock + zone so nothing depends on the machine).
 */
class CommitmentExtractorTest {

    private val zone: ZoneId = ZoneId.of("UTC")
    private val now: Long = ZonedDateTime.of(2026, 10, 7, 12, 0, 0, 0, zone).toInstant().toEpochMilli()

    private fun ms(y: Int, m: Int, d: Int, h: Int, mi: Int): Long =
        LocalDateTime.of(y, m, d, h, mi).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `prompt states the strict contract`() {
        val prompt = buildCommitmentExtractionPrompt("user: I will send it Friday")
        assertTrue(prompt.contains("\"commitments\""))
        assertTrue(prompt.contains("At most 3"))
        assertTrue(prompt.contains("user: I will send it Friday"))
    }

    @Test
    fun `parses text and resolves due in the given zone`() {
        val drafts = parseCommitments(
            """{"commitments":[{"text":"Send Sarah the draft","due":"2026-10-09T18:00"},{"text":"Book the dentist appointment","due":null}]}""",
            now, zone,
        )
        assertEquals(2, drafts.size)
        assertEquals(ms(2026, 10, 9, 18, 0), drafts[0].dueAt)
        assertEquals("Send Sarah the draft", drafts[0].text)
        assertNull(drafts[1].dueAt)
    }

    @Test
    fun `strips fences and drops malformed items`() {
        val raw = "```json\n" +
            "{\"commitments\":[{\"text\":\"short\"},{\"text\":\"Call the insurance company about the claim\"},{\"due\":\"2026-10-09T10:00\"}]}\n" +
            "```"
        val drafts = parseCommitments(raw, now, zone)
        assertEquals(listOf("Call the insurance company about the claim"), drafts.map { it.text })
    }

    @Test
    fun `caps at three and rejects absurd due dates`() {
        val body = (1..5).joinToString(",") { "{\"text\":\"Commitment number $it is long enough\"}" }
        assertEquals(3, parseCommitments("{\"commitments\":[$body]}", now, zone).size)

        val farFuture = parseCommitments(
            """{"commitments":[{"text":"Plan the launch party properly","due":"2099-01-01T09:00"}]}""",
            now, zone,
        )
        assertNull(farFuture[0].dueAt)

        val garbageDate = parseCommitments(
            """{"commitments":[{"text":"Plan the launch party properly","due":"not a date"}]}""",
            now, zone,
        )
        assertNull(garbageDate[0].dueAt)
    }

    @Test
    fun `both prompts state the day, weekday and time so tomorrow and on Friday resolve`() {
        val baku = ZonedDateTime.of(2026, 11, 28, 14, 5, 0, 0, ZoneId.of("Asia/Baku"))
        val line = "Now: Saturday 2026-11-28 14:05 (Asia/Baku)"
        val standalone = buildCommitmentExtractionPrompt("user: call mom tomorrow at 6", baku)
        val combined = me.rerere.rikkahub.data.ai.buildCombinedExtractionPrompt("user: call mom tomorrow at 6", now = baku)
        assertTrue(standalone, standalone.contains(line))
        assertTrue(combined, combined.contains(line))
        assertTrue(combined, combined.contains("today is 2026-11-28"))
    }

    @Test
    fun `a day with no time becomes 09-00`() {
        // Fix round 1, I5: "pay the rent on Friday" had to carry an HH:MM, so it came back as 00:00
        // and rang at midnight. The prompt asks for the date alone, and a date alone is 09:00.
        val drafts = parseCommitments(
            """{"commitments":[{"text":"Pay the rent to the landlord","due":"2026-10-09"}]}""",
            now, zone,
        )
        assertEquals(ms(2026, 10, 9, 9, 0), drafts.single().dueAt)
        val prompt = buildCommitmentExtractionPrompt("user: I have to pay the rent on Friday")
        assertTrue(prompt, prompt.contains("YYYY-MM-DD alone"))
    }

    @Test
    fun `garbage replies yield nothing`() {
        assertEquals(emptyList<CommitmentDraft>(), parseCommitments("sorry, no json here", now, zone))
        assertEquals(emptyList<CommitmentDraft>(), parseCommitments("", now, zone))
    }
}
