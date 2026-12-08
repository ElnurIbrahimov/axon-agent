package me.rerere.rikkahub.ui.pages.stats

import me.rerere.rikkahub.data.db.dao.MessageCostBucket
import me.rerere.rikkahub.data.db.dao.MessageDayCount
import me.rerere.rikkahub.data.db.dao.MessageStatsRow
import me.rerere.rikkahub.data.db.dao.MessageTokenStats
import me.rerere.rikkahub.data.db.dao.messageCostBuckets
import me.rerere.rikkahub.data.db.dao.messageCountPerDay
import me.rerere.rikkahub.data.db.dao.messageTokenStats
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Stats page reads every stored message once, grouped by (day, chat, model); these turn that
 * read into the totals, the activity map and the cost buckets. The SQL itself runs on a device
 * (MessageNodeStatsTest, which also compares it with the three queries it replaced): the JVM test
 * SQLite has no JSON functions.
 */
class MessageStatsFoldTest {

    private val rows = listOf(
        // Dana's chat on the 12th: her two questions, then two replies from one model.
        MessageStatsRow(day = "2026-08-12", conversationId = "dana", messageCount = 2, userMessagesInWindow = 2),
        MessageStatsRow(
            day = "2026-08-12", conversationId = "dana", modelId = "m-1", messageCount = 2,
            promptTokens = 120, completionTokens = 45, cachedTokens = 20,
            usageMessages = 2, usagePromptTokens = 120, usageCompletionTokens = 45, usageCachedTokens = 20,
            usageCacheWriteTokens = 5, usageCacheWrite1hTokens = 1, usageReportedCostUsd = 0.75,
        ),
        // Sam asked once the same day.
        MessageStatsRow(day = "2026-08-12", conversationId = "sam", messageCount = 1, userMessagesInWindow = 1),
        // A reply with usage but no date: in the totals, never in a cost bucket.
        MessageStatsRow(conversationId = "sam", modelId = "m-1", messageCount = 1, promptTokens = 11, completionTokens = 1),
        // Before the activity map started: in the totals, not on the map.
        MessageStatsRow(day = "2025-01-01", conversationId = "leonie", messageCount = 3),
        // A reply on the 13th with nothing of his that day.
        MessageStatsRow(
            day = "2026-08-13", conversationId = "dana", modelId = "m-2", messageCount = 1,
            promptTokens = 7, completionTokens = 3,
            usageMessages = 1, usagePromptTokens = 7, usageCompletionTokens = 3, usageReportedCostUsd = 0.5,
        ),
    )

    @Test
    fun `the totals count every message and every token`() {
        assertEquals(
            MessageTokenStats(totalMessages = 10, promptTokens = 138, completionTokens = 49, cachedTokens = 20),
            messageTokenStats(rows),
        )
    }

    @Test
    fun `his messages add up per day across chats, and days without one are left out`() {
        assertEquals(listOf(MessageDayCount("2026-08-12", 3)), messageCountPerDay(rows))
    }

    @Test
    fun `only groups with usage since the cost start become cost buckets, in read order`() {
        assertEquals(
            listOf(
                MessageCostBucket(
                    day = "2026-08-12", conversationId = "dana", modelId = "m-1",
                    promptTokens = 120, completionTokens = 45, cachedTokens = 20,
                    cacheWriteTokens = 5, cacheWrite1hTokens = 1, reportedCostUsd = 0.75,
                ),
                MessageCostBucket(
                    day = "2026-08-13", conversationId = "dana", modelId = "m-2",
                    promptTokens = 7, completionTokens = 3, reportedCostUsd = 0.5,
                ),
            ),
            messageCostBuckets(rows),
        )
    }

    @Test
    fun `no stored messages read as empty stats`() {
        assertEquals(MessageTokenStats(), messageTokenStats(emptyList()))
        assertEquals(emptyList<MessageDayCount>(), messageCountPerDay(emptyList()))
        assertEquals(emptyList<MessageCostBucket>(), messageCostBuckets(emptyList()))
    }
}
