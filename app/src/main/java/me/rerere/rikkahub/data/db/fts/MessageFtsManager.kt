package me.rerere.rikkahub.data.db.fts

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.allNodes
import java.time.Instant

data class MessageSearchResult(
    val nodeId: String,
    val messageId: String,
    val conversationId: String,
    val title: String,
    val updateAt: Instant,
    val snippet: String,
    /** SOTA round - true when this hit came from the semantic arm (no FTS match). */
    val semanticOnly: Boolean = false,
)

enum class MessageSearchSort(val orderBy: String) {
    RELEVANCE("rank, update_at DESC"),
    NEWEST_FIRST("update_at DESC, rank"),
    OLDEST_FIRST("update_at ASC, rank"),
}

private const val TAG = "MessageFtsManager"

/**
 * Schema for the message_fts FTS5 virtual table. Defined here so the table-init path in
 * DataSourceModule and the Doctor's "rebuild search index" repair path use the same DDL.
 * If the columns ever change, both the CREATE in DataSourceModule and the INSERT in
 * [MessageFtsManager.indexConversation] need updating in lock-step.
 */
const val MESSAGE_FTS_CREATE_SQL = """
    CREATE VIRTUAL TABLE IF NOT EXISTS message_fts USING fts5(
        text,
        node_id UNINDEXED,
        message_id UNINDEXED,
        conversation_id UNINDEXED,
        title UNINDEXED,
        update_at UNINDEXED,
        tokenize = 'simple'
    )
"""

class MessageFtsManager(private val database: AppDatabase) {

    private val db get() = database.openHelper.writableDatabase

    /**
     * Drop and recreate the message_fts virtual table. Use this when SQLite reports
     * a malformed inverted index (PRAGMA integrity_check) — DELETE-from-FTS5 doesn't
     * free corrupted index pages, only DROP TABLE does. Safe because message_fts is a
     * standalone search projection; the actual content lives in `messages` and gets
     * reinserted by the caller (see [me.rerere.rikkahub.data.repository.ConversationRepository.rebuildAllIndexes]).
     */
    suspend fun dropAndRecreate() = withContext(Dispatchers.IO) {
        db.execSQL("DROP TABLE IF EXISTS message_fts")
        db.execSQL(MESSAGE_FTS_CREATE_SQL.trimIndent())
    }

    suspend fun indexConversation(conversation: Conversation) = withContext(Dispatchers.IO) {
        val conversationId = conversation.id.toString()
        val title = conversation.title
        val updateAt = conversation.updateAt.toEpochMilli().toString()

        // 2026-10-03 perf round - incremental: read what is already indexed and write only
        // the delta (new messages, edited texts, removed messages) instead of deleting and
        // reinserting every row of the conversation on every save.
        // This read scans message_fts because fts5 cannot
        // index its UNINDEXED conversation_id column; rows are tiny and the cost is
        // ms-level today. The fix if libraries grow is a side map table
        // (conversation_id -> message_id -> text_hash) diffed instead of message_fts.
        val existing = HashMap<String, String>()
        db.query(
            "SELECT message_id, text FROM message_fts WHERE conversation_id = ?",
            arrayOf(conversationId),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                existing[cursor.getString(0)] = cursor.getString(1)
            }
        }
        val plan = computeFtsSyncPlan(existing, ftsRowsOf(conversation))

        db.beginTransaction()
        try {
            plan.deleteMessageIds.chunked(FTS_DELETE_CHUNK).forEach { chunk ->
                val placeholders = chunk.joinToString(",") { "?" }
                db.execSQL(
                    "DELETE FROM message_fts WHERE conversation_id = ? AND message_id IN ($placeholders)",
                    arrayOf(conversationId, *chunk.toTypedArray()),
                )
            }
            plan.insertRows.forEach { row ->
                // per-row delete first so this also covers an EDITED message
                // (same message_id, new text) with a single code path
                db.execSQL(
                    "DELETE FROM message_fts WHERE conversation_id = ? AND message_id = ?",
                    arrayOf(conversationId, row.messageId),
                )
                db.execSQL(
                    "INSERT INTO message_fts(text, node_id, message_id, conversation_id, title, update_at) VALUES (?, ?, ?, ?, ?, ?)",
                    arrayOf(row.text, row.nodeId, row.messageId, conversationId, title, updateAt),
                )
            }
            // refresh the denormalized title/update_at columns for surviving rows in one statement
            db.execSQL(
                "UPDATE message_fts SET title = ?, update_at = ? WHERE conversation_id = ?",
                arrayOf(title, updateAt, conversationId),
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    suspend fun deleteConversation(conversationId: String) = withContext(Dispatchers.IO) {
        db.execSQL("DELETE FROM message_fts WHERE conversation_id = ?", arrayOf(conversationId))
    }

    /**
     * Narrow update of the denormalized `title` column for a rename, without touching the
     * indexed message rows. Use this instead of [indexConversation] when only the title
     * changed, so a title-only rename doesn't require deleting/reinserting every message.
     */
    suspend fun updateConversationTitle(conversationId: String, title: String) = withContext(Dispatchers.IO) {
        db.execSQL(
            "UPDATE message_fts SET title = ? WHERE conversation_id = ?",
            arrayOf(title, conversationId)
        )
    }

    suspend fun deleteAll() = withContext(Dispatchers.IO) {
        db.execSQL("DELETE FROM message_fts")
    }

    /** True when the keyword index holds any row; false when it is empty or cannot be read. */
    suspend fun hasRows(): Boolean = withContext(Dispatchers.IO) {
        runCatching { db.query("SELECT 1 FROM message_fts LIMIT 1").use { it.moveToFirst() } }
            .onFailure { Log.w(TAG, "message_fts could not be read", it) }
            .getOrDefault(false)
    }

    /**
     * The custom FTS5 functions (`jieba_query` tokenizer and
     * `simple_snippet`) come from native extensions loaded when the database is created.
     * The CREATION path already degrades when they are unavailable, but the QUERY path used
     * to call them unconditionally: a build where the extension failed to load threw
     * SQLiteException on every search. Probe once (cheap, cached), then route to a bounded
     * LIKE scan with a Kotlin snippet instead of failing.
     */
    private var nativeSearchSupport: Boolean? = null

    internal suspend fun nativeSearchFunctionsAvailable(): Boolean = withContext(Dispatchers.IO) {
        nativeSearchSupport ?: runCatching {
            db.query(
                "SELECT jieba_query(?), simple_snippet(message_fts, 0, '[', ']', '...', 1) " +
                    "FROM message_fts LIMIT 0",
                arrayOf("probe"),
            ).close()
            true
        }.getOrElse { false }.also { nativeSearchSupport = it }
    }

    suspend fun search(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: String? = null,
    ): List<MessageSearchResult> = withContext(Dispatchers.IO) {
        if (nativeSearchFunctionsAvailable()) {
            runCatching { nativeSearch(keyword, sort, assistantId) }.getOrElse { error ->
                Log.w(TAG, "native FTS search unavailable at query time; using lexical fallback", error)
                runCatching { lexicalSearch(keyword, assistantId) }.getOrElse { emptyList() }
            }
        } else {
            // Extension missing: a LIKE scan over the projection is slower but keeps search
            // (and the whole search UI) alive. Snippets are computed in Kotlin below.
            runCatching { lexicalSearch(keyword, assistantId) }.getOrElse { emptyList() }
        }
    }

    private fun nativeSearch(
        keyword: String,
        sort: MessageSearchSort,
        assistantId: String?,
    ): List<MessageSearchResult> {
        val results = mutableListOf<MessageSearchResult>()
        val assistantFilter = if (assistantId != null) {
            """
            AND EXISTS (
                SELECT 1 FROM conversationentity AS conversation
                WHERE conversation.id = message_fts.conversation_id
                  AND conversation.assistant_id = ?
            )
            """.trimIndent()
        } else {
            ""
        }
        val cursor = db.query(
            """
            SELECT node_id, message_id, conversation_id, title, update_at,
                   simple_snippet(message_fts, 0, '[', ']', '...', 30) AS snippet
            FROM message_fts
            WHERE text MATCH jieba_query(?)
            $assistantFilter
            -- deep-20 C06 - incognito conversations never feed another surface: they are
            -- excluded from the cross-conversation search index unconditionally (the
            -- assistant filter above is optional; this one is not).
            AND NOT EXISTS (
                SELECT 1 FROM conversationentity AS ephemeral
                WHERE ephemeral.id = message_fts.conversation_id
                  AND ephemeral.is_ephemeral = 1
            )
            ORDER BY ${sort.orderBy}
            LIMIT 50
            """.trimIndent(),
            if (assistantId != null) arrayOf(keyword, assistantId) else arrayOf(keyword)
        )
        // The query is the user's own chat text against a private
        // local DB; keep it out of release logcat.
        if (me.rerere.common.android.Logging.isDebugLoggingEnabled()) {
            Log.i(TAG, "search: $keyword")
        }
        cursor.use {
            while (it.moveToNext()) {
                results.add(
                    MessageSearchResult(
                        nodeId = it.getString(0),
                        messageId = it.getString(1),
                        conversationId = it.getString(2),
                        title = it.getString(3),
                        updateAt = Instant.ofEpochMilli(it.getLong(4)),
                        snippet = it.getString(5),
                    )
                )
            }
        }
        return results
    }

    /**
     * Bounded fallback used when the native FTS functions are unavailable. Same assistant /
     * incognito filters as [nativeSearch]; ordering falls back to recency (there is no
     * rank() without the custom tokenizer) and the snippet is computed in Kotlin.
     */
    private fun lexicalSearch(
        keyword: String,
        assistantId: String?,
    ): List<MessageSearchResult> {
        val needle = keyword.trim().takeIf { it.isNotEmpty() } ?: return emptyList()
        val results = mutableListOf<MessageSearchResult>()
        val assistantFilter = if (assistantId != null) {
            """
            AND EXISTS (
                SELECT 1 FROM conversationentity AS conversation
                WHERE conversation.id = message_fts.conversation_id
                  AND conversation.assistant_id = ?
            )
            """.trimIndent()
        } else {
            ""
        }
        val pattern = "%${escapeLikePattern(needle)}%"
        val args = if (assistantId != null) arrayOf(pattern, assistantId) else arrayOf(pattern)
        db.query(
            """
            SELECT node_id, message_id, conversation_id, title, update_at, text
            FROM message_fts
            WHERE text LIKE ? ESCAPE '\'
            $assistantFilter
            AND NOT EXISTS (
                SELECT 1 FROM conversationentity AS ephemeral
                WHERE ephemeral.id = message_fts.conversation_id
                  AND ephemeral.is_ephemeral = 1
            )
            ORDER BY update_at DESC
            LIMIT 50
            """.trimIndent(),
            args,
        ).use { cursor ->
            while (cursor.moveToNext()) {
                results.add(
                    MessageSearchResult(
                        nodeId = cursor.getString(0),
                        messageId = cursor.getString(1),
                        conversationId = cursor.getString(2),
                        title = cursor.getString(3),
                        updateAt = Instant.ofEpochMilli(cursor.getLong(4)),
                        snippet = lexicalSnippet(cursor.getString(5), needle),
                    )
                )
            }
        }
        return results
    }

    /**
     * SOTA round - every indexed row (bounded scan) for the embedding backfill: the caller
     * compares text hashes and embeds only what is missing or stale.
     */
    internal suspend fun allRows(limit: Int = 20_000): List<FtsRow> = withContext(Dispatchers.IO) {
        val rows = mutableListOf<FtsRow>()
        db.query(
            // Join the conversation stamp so backfilled rows get a real
            // (never-too-old) message_at instead of the embedding refresh time.
            "SELECT f.message_id, f.node_id, f.conversation_id, f.text, c.update_at " +
                "FROM message_fts f LEFT JOIN ConversationEntity c ON c.id = f.conversation_id LIMIT ?",
            arrayOf(limit),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rows.add(
                    FtsRow(
                        messageId = cursor.getString(0),
                        nodeId = cursor.getString(1),
                        conversationId = cursor.getString(2),
                        text = cursor.getString(3),
                        messageAt = if (cursor.isNull(4)) null else cursor.getLong(4),
                    )
                )
            }
        }
        rows
    }

    /**
     * SOTA round - result rows for the semantic arm's message ids (plain-prefix snippet, no
     * match highlight). Optional assistant filter mirrors [search].
     */
    suspend fun rowsForMessageIds(
        ids: List<String>,
        assistantId: String? = null,
    ): List<MessageSearchResult> = withContext(Dispatchers.IO) {
        if (ids.isEmpty()) return@withContext emptyList()
        val out = mutableListOf<MessageSearchResult>()
        val assistantFilter = if (assistantId != null) {
            "AND EXISTS (SELECT 1 FROM conversationentity AS conversation WHERE conversation.id = message_fts.conversation_id AND conversation.assistant_id = ?)"
        } else {
            ""
        }
        ids.chunked(FTS_DELETE_CHUNK).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val args = if (assistantId != null) (chunk + assistantId).toTypedArray() else chunk.toTypedArray()
            db.query(
                "SELECT node_id, message_id, conversation_id, title, update_at, substr(text, 1, 200) FROM message_fts WHERE message_id IN ($placeholders) $assistantFilter",
                args,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    out.add(
                        MessageSearchResult(
                            nodeId = cursor.getString(0),
                            messageId = cursor.getString(1),
                            conversationId = cursor.getString(2),
                            title = cursor.getString(3),
                            updateAt = Instant.ofEpochMilli(cursor.getLong(4)),
                            snippet = cursor.getString(5),
                        )
                    )
                }
            }
        }
        out
    }
}

/** The search rows of [conversation]: one per message with text, by message id, versions not shown included. */
internal fun ftsRowsOf(conversation: Conversation): LinkedHashMap<String, FtsRow> {
    val conversationId = conversation.id.toString()
    val rows = LinkedHashMap<String, FtsRow>()
    conversation.allNodes().forEach { node ->
        node.messages.forEach { message ->
            val text = message.extractFtsText()
            // Whispers stay out of the index: conversation_search runs for any member of the
            // room, so an indexed whisper could be found by the members it was kept from.
            val whisper = message.annotations.any {
                it is me.rerere.ai.ui.UIMessageAnnotation.RoomTurn && it.reason == me.rerere.rikkahub.room.RoomProjection.WHISPER_REASON
            }
            if (text.isNotBlank() && !whisper) {
                rows[message.id.toString()] = FtsRow(
                    messageId = message.id.toString(),
                    nodeId = node.id.toString(),
                    conversationId = conversationId,
                    text = text,
                )
            }
        }
    }
    return rows
}

internal fun UIMessage.extractFtsText(): String =
    parts.filterIsInstance<UIMessagePart.Text>()
        .joinToString("\n") { it.text }
        .take(10_000)

/** SQLite's default bind-variable limit is 999; keep delete chunks well under it. */
private const val FTS_DELETE_CHUNK = 400

/** One message row to (re)insert into message_fts. */
internal data class FtsRow(
    val messageId: String,
    val nodeId: String,
    /** SOTA round - carried so the embedding backfill can store per-conversation rows. */
    val conversationId: String = "",
    val text: String,
    /**
     * Conservative message time for the embedding backfill: the owning
     * conversation's update_at (exact per-message times live only in the node JSON). Null
     * when the conversation row is gone.
     */
    val messageAt: Long? = null,
)

/** Delta between the indexed rows of one conversation and the in-memory messages. */
internal data class FtsSyncPlan(
    val deleteMessageIds: List<String>,
    val insertRows: List<FtsRow>,
)

/**
 * 2026-10-03 perf round - pure diff for [MessageFtsManager.indexConversation]:
 * delete rows whose message_id vanished, (re)insert rows whose text is new or changed.
 * Top-level + internal so it is unit-testable without SQLite (see FtsSyncPlanTest).
 */
internal fun computeFtsSyncPlan(
    existing: Map<String, String>,
    incoming: Map<String, FtsRow>,
): FtsSyncPlan {
    val deleteIds = existing.keys.filter { it !in incoming }
    val insertRows = incoming.values.filter { existing[it.messageId] != it.text }
    return FtsSyncPlan(deleteMessageIds = deleteIds, insertRows = insertRows)
}

/**
 * Escapes LIKE metacharacters so user text is matched literally
 * by the fallback scan (the native path never needed this because MATCH tokenizes).
 */
internal fun escapeLikePattern(keyword: String): String = buildString {
    for (character in keyword) {
        if (character == '\\' || character == '%' || character == '_') append('\\')
        append(character)
    }
}

/**
 * The Kotlin snippet for the lexical fallback: first match of the
 * first query word, with a [radius]-character context and bracketed hit, ellipses at the
 * edges. Returns the leading text when nothing matches (LIKE already matched the whole
 * phrase, so this only varies for multi-word queries and case folding).
 */
internal fun lexicalSnippet(text: String, keyword: String, radius: Int = 30): String {
    if (text.isEmpty()) return ""
    val firstWord = keyword.trim()
        .split(Regex("\\s+"))
        .firstOrNull { it.isNotEmpty() }
        ?: return text.take(radius * 2)
    val index = text.indexOf(firstWord, ignoreCase = true)
    if (index < 0) return text.take(radius * 2)
    val start = (index - radius).coerceAtLeast(0)
    val end = (index + firstWord.length + radius).coerceAtMost(text.length)
    return buildString {
        if (start > 0) append("...")
        append(text, start, index)
        append('[').append(text, index, index + firstWord.length).append(']')
        append(text, index + firstWord.length, end)
        if (end < text.length) append("...")
    }
}
