package me.rerere.rikkahub.data.db.fts

import me.rerere.common.crypto.sha256Hex

import java.time.Instant
import kotlin.uuid.Uuid
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.memory.messageEmbedRows
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA round - pure helpers behind hybrid search and the message-embedding cache:
 * merge semantics, skip-hash stability and the embeddable-row filter.
 */
class SearchMergeTest {

    private fun result(
        messageId: String,
        minutes: Long,
        semanticOnly: Boolean = false,
    ) = MessageSearchResult(
        nodeId = "n-$messageId",
        messageId = messageId,
        conversationId = "c1",
        title = "t",
        updateAt = Instant.ofEpochMilli(minutes * 60_000),
        snippet = "s",
        semanticOnly = semanticOnly,
    )

    @Test
    fun `merge fuses the arms by rank and flags semantic-only hits`() {
        // dig 03 F3 - RRF: "b" is rank 0 in BOTH arms, so it leads; "a" (keyword rank 1)
        // edges out "c" (semantic rank 1) by the 1/60-vs-1/61 gap; only "c" is semantic-only.
        val fts = listOf(result("a", 3), result("b", 2))
        val semantic = listOf(result("b", 2), result("c", 1))
        val merged = mergeSearchResults(fts, semantic, MessageSearchSort.RELEVANCE)
        assertEquals(listOf("b", "a", "c"), merged.map { it.messageId })
        assertFalse(merged[0].semanticOnly)
        assertFalse(merged[1].semanticOnly)
        assertTrue(merged[2].semanticOnly)
    }

    @Test
    fun `a perfect semantic hit outranks lower keyword hits`() {
        // dig 03 F3 - the old append-only merge trapped this case below every keyword hit.
        val fts = listOf(result("k1", 3), result("k2", 2), result("k3", 1))
        val semantic = listOf(result("k3", 1))
        val merged = mergeSearchResults(fts, semantic, MessageSearchSort.RELEVANCE)
        assertEquals("k3", merged.first().messageId)
        assertEquals(listOf("k3", "k1", "k2"), merged.map { it.messageId })
        assertFalse("k3 is a keyword hit too", merged.first().semanticOnly)
    }

    @Test
    fun `merge returns fts unchanged when the semantic arm is empty or redundant`() {
        val fts = listOf(result("a", 3))
        assertEquals(fts, mergeSearchResults(fts, emptyList(), MessageSearchSort.RELEVANCE))
        assertEquals(
            fts,
            mergeSearchResults(fts, listOf(result("a", 3)), MessageSearchSort.RELEVANCE),
        )
    }

    @Test
    fun `the same chat and message returned twice by the index comes back once`() {
        // The search page keys message rows by chat and message; a repeated pair crashes the list.
        val fts = listOf(result("a", 3), result("a", 3), result("b", 2))
        val merged = mergeSearchResults(fts, emptyList(), MessageSearchSort.RELEVANCE)
        assertEquals(listOf("a", "b"), merged.map { it.messageId })
    }

    @Test
    fun `the same message id in two chats is kept for each chat`() {
        // The index is unique only per chat, so the pair, not the message id, decides.
        val first = result("a", 3)
        val second = first.copy(conversationId = "c2")
        val merged = mergeSearchResults(listOf(first, second), emptyList(), MessageSearchSort.RELEVANCE)
        assertEquals(listOf("c1", "c2"), merged.map { it.conversationId })
    }

    @Test
    fun `date sorts re-order the merged list`() {
        val fts = listOf(result("a", 5))
        val semantic = listOf(result("b", 9))
        val newest = mergeSearchResults(fts, semantic, MessageSearchSort.NEWEST_FIRST)
        assertEquals(listOf("b", "a"), newest.map { it.messageId })
        val oldest = mergeSearchResults(fts, semantic, MessageSearchSort.OLDEST_FIRST)
        assertEquals(listOf("a", "b"), oldest.map { it.messageId })
    }

    @Test
    fun `skip hash is stable and distinguishes any content change`() {
        assertEquals(sha256Hex("hello world"), sha256Hex("hello world"))
        assertFalse(sha256Hex("hello world") == sha256Hex("hello world!"))
        assertEquals(64, sha256Hex("x").length)
    }

    @Test
    fun `embed rows skip short or empty messages and dedupe by id`() {
        val long = "This is a sufficiently long message for embedding."
        val user = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(long)))
        val short = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("hi")))
        val blank = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("   ")))
        val conversation = Conversation(
            id = Uuid.parse("00000000-0000-0000-0000-000000000001"),
            assistantId = Uuid.parse("00000000-0000-0000-0000-000000000002"),
            messageNodes = listOf(MessageNode(id = Uuid.random(), messages = listOf(user, short, blank))),
        )
        val rows = messageEmbedRows(conversation)
        assertEquals(1, rows.size)
        assertEquals(user.id.toString(), rows.first().messageId)
        assertTrue(rows.first().text.startsWith("This is a sufficiently"))
    }

    @Test
    fun `embed rows cap the text at the embedding limit`() {
        val huge = "a".repeat(10_000)
        val message = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(huge)))
        val conversation = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            messageNodes = listOf(MessageNode(id = Uuid.random(), messages = listOf(message))),
        )
        assertEquals(4_000, messageEmbedRows(conversation).first().text.length)
    }

    @Test
    fun `embed rows carry the message's own timestamp`() {
        // ten-lens 2026-10-12 (improvement I2.3) - the semantic-search window must key on
        // the MESSAGE's time, not on when the embedding row happened to be (re)written.
        val createdAt = LocalDateTime(2026, 10, 1, 12, 0, 0)
        val message = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("This message carries its own timestamp.")),
            createdAt = createdAt,
        )
        val conversation = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            messageNodes = listOf(MessageNode(id = Uuid.random(), messages = listOf(message))),
        )
        val expected = createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds()
        assertEquals(expected, messageEmbedRows(conversation).first().messageAt)
    }
}
