package me.rerere.rikkahub.data.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val DAY = 24L * 60 * 60 * 1000

class CompanionStoreTest {

    @Test
    fun `applyTurn increments turns and tracks distinct conversations`() {
        val start = CompanionRecord(firstChatAtMs = 1_000L)
        val afterFirst = applyTurn(start, "conv-a", 1_000L)
        assertEquals(1L, afterFirst.turns)
        assertEquals(listOf("conv-a"), afterFirst.conversationIds)

        val afterSecond = applyTurn(afterFirst, "conv-a", 2_000L)
        assertEquals(2L, afterSecond.turns)
        assertEquals(1, afterSecond.conversations)

        val afterNewConv = applyTurn(afterSecond, "conv-b", 3_000L)
        assertEquals(2, afterNewConv.conversations)
    }

    @Test
    fun `applyTurn caps tracked conversation ids`() {
        var record = CompanionRecord(firstChatAtMs = 0L)
        repeat(MAX_TRACKED_CONVERSATIONS + 10) { index ->
            record = applyTurn(record, "conv-$index", 0L)
        }
        assertEquals(MAX_TRACKED_CONVERSATIONS, record.conversations)
        assertEquals(MAX_TRACKED_CONVERSATIONS + 10L, record.turns)
    }

    @Test
    fun `milestones are recorded once with their earning time`() {
        var record = CompanionRecord(firstChatAtMs = 0L)
        repeat(100) { record = applyTurn(record, "conv-a", 5_000L) }
        assertEquals(5_000L, record.milestones[CompanionMilestones.TURNS_100])

        // Further turns don't rewrite the earned timestamp.
        record = applyTurn(record, "conv-a", 9_999L)
        assertEquals(5_000L, record.milestones[CompanionMilestones.TURNS_100])
    }

    @Test
    fun `day milestones follow the backdated first chat`() {
        val firstChat = 1_000_000L
        val record = applyTurn(
            CompanionRecord(firstChatAtMs = firstChat),
            "conv-a",
            firstChat + 31 * DAY,
        )
        assertTrue(CompanionMilestones.DAYS_30 in record.milestones)
        assertTrue(CompanionMilestones.DAYS_100 !in record.milestones)
    }

    @Test
    fun `snippet is null before any turn and null for missing records`() {
        assertNull(companionSnippet(null, 0L))
        assertNull(companionSnippet(CompanionRecord(firstChatAtMs = 0L), 0L))
    }

    @Test
    fun `snippet carries days, counts and honesty line`() {
        val firstChat = 0L
        var record = CompanionRecord(firstChatAtMs = firstChat)
        record = applyTurn(record, "conv-a", 30 * DAY)
        record = applyTurn(record, "conv-b", 30 * DAY)

        val snippet = companionSnippet(record, 35 * DAY)!!
        assertTrue(snippet.contains("## Continuity"))
        assertTrue(snippet.contains("1mo"))
        // Full-protocol round - `turns` counts assistant turns, not messages.
        assertTrue(snippet.contains("2 turns"))
        assertTrue(snippet.contains("2 conversation"))
        assertTrue(snippet.contains("never fabricate"))
        assertTrue(snippet.contains("1 month together")) // days_30 milestone label
    }

    @Test
    fun `snippet day label switches at a year`() {
        var record = CompanionRecord(firstChatAtMs = 0L)
        record = applyTurn(record, "conv-a", 400 * DAY)
        val snippet = companionSnippet(record, 400 * DAY)!!
        assertTrue(snippet.contains("1y"))
        assertTrue(snippet.contains("1 year together"))
    }
}
