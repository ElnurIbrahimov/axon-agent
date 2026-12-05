package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity

@Dao
interface MessageNodeDAO {
    // 使用与 messages 相同的 JSON 编码，保守保留所有分支中出现的 URL。
    // One instr() scan per candidate file; the caller
    // (cleanupQueuedAttachments) runs on a background scope over a handful of files, so a
    // batched single-pass query is deferred until attachment volumes justify it.
    @Query("SELECT EXISTS(SELECT 1 FROM message_node WHERE instr(messages, :encodedFileUrl) > 0)")
    suspend fun hasFileReference(encodedFileUrl: String): Boolean

    /**
     * Conversations whose NEWEST node still carries a Pending tool part:
     * the boot sweep used to scan only the newest 20 per assistant, leaving older wedged
     * conversations unable to accept a send. [pendingMarker] is the serialized form of
     * ToolApprovalState.Pending, pinned against serializer drift by PendingToolMarkerTest.
     */
    @Query(
        "SELECT DISTINCT mn.conversation_id FROM message_node mn " +
            "WHERE mn.branch_owner IS NULL " +
            "AND mn.node_index = (SELECT MAX(m2.node_index) FROM message_node m2 WHERE m2.conversation_id = mn.conversation_id AND m2.branch_owner IS NULL) " +
            "AND instr(mn.messages, :pendingMarker) > 0"
    )
    suspend fun conversationIdsWithPendingTool(pendingMarker: String): List<String>

    /** The messages shown in the chat (stashed versions are left out). */
    @Query("SELECT * FROM message_node WHERE conversation_id = :conversationId AND branch_owner IS NULL ORDER BY node_index ASC")
    suspend fun getNodesOfConversation(conversationId: String): List<MessageNodeEntity>

    @Query(
        "SELECT * FROM message_node WHERE conversation_id = :conversationId AND branch_owner IS NULL " +
            "ORDER BY node_index ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getNodesOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int
    ): List<MessageNodeEntity>

    /** The later messages other versions keep while they are not shown. */
    @Query(
        "SELECT * FROM message_node WHERE conversation_id = :conversationId AND branch_owner IS NOT NULL " +
            "ORDER BY branch_owner ASC, node_index ASC LIMIT :limit OFFSET :offset"
    )
    suspend fun getStashedNodesOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int
    ): List<MessageNodeEntity>

    /**
     * Batched read for list surfaces (recent conversations,
     * assistant deletion): one query for every conversation instead of one query per row.
     */
    @Query(
        "SELECT * FROM message_node WHERE conversation_id IN (:conversationIds) " +
            "ORDER BY conversation_id ASC, node_index ASC"
    )
    suspend fun getNodesOfConversations(conversationIds: List<String>): List<MessageNodeEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(nodes: List<MessageNodeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(node: MessageNodeEntity)

    @Update
    suspend fun update(node: MessageNodeEntity)


    @Query("DELETE FROM message_node WHERE id = :nodeId")
    suspend fun deleteById(nodeId: String)

    /**
     * 2026-10-03 perf round - identity-relevant columns for the diff-sync write path
     * (delete removed / insert new / update changed) that replaced the per-save
     * delete-all + reinsert-all rewrite.
     */
    @Query(
        // Identity only: the full messages text of every row used to
        // be loaded on every streaming save; content is now fetched (nodeMessagesByIds)
        // only for the rows whose diff cannot be decided by identity.
        "SELECT id, node_index AS nodeIndex, select_index AS selectIndex, " +
            "branch_owner AS branchOwner, branched " +
            "FROM message_node WHERE conversation_id = :conversationId"
    )
    suspend fun nodeFingerprints(conversationId: String): List<NodeFingerprint>

    /** Content for only the rows whose diff needs it. */
    @Query("SELECT id, messages FROM message_node WHERE id IN (:ids)")
    suspend fun nodeMessagesByIds(ids: List<String>): List<NodeMessagesRow>

    @Query("DELETE FROM message_node WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    // 使用 @RawQuery 绕过 Room 编译期校验，以便使用 json_each() 虚拟表
    @RawQuery
    suspend fun getTokenStatsRaw(query: SupportSQLiteQuery): MessageTokenStats

    @RawQuery
    suspend fun getMessageCountPerDayRaw(query: SupportSQLiteQuery): List<MessageDayCount>

    @RawQuery
    suspend fun getCostAggregatesRaw(query: SupportSQLiteQuery): List<MessageCostBucket>

    /** Memory plan 2.2 - node rows for the say-do miner ([sayDoCandidateNodes]). */
    @RawQuery
    suspend fun getNodesRaw(query: SupportSQLiteQuery): List<MessageNodeEntity>

    /** See [getRedoCountsPerDay]. */
    @RawQuery
    suspend fun getRedoCountsPerDayRaw(query: SupportSQLiteQuery): List<MessageRedoDay>
}

data class MessageTokenStats(
    val totalMessages: Int = 0,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
)

data class MessageDayCount(val day: String, val count: Int)

/** Projection for [MessageNodeDAO.nodeFingerprints] - one persisted row's sync-relevant fields. */
data class NodeFingerprint(
    val id: String,
    val nodeIndex: Int,
    val selectIndex: Int,
    /** Null when the identity-only query was used; content is only
     *  fetched for rows whose diff needs it (see [MessageNodeDAO.nodeMessagesByIds]). */
    val messages: String? = null,
    val branchOwner: String? = null,
    val branched: Boolean = false,
)

/** One row's encoded messages, fetched on demand for diff-deciding. */
data class NodeMessagesRow(
    val id: String,
    val messages: String,
)

// 在 json_each() 的参数内校验 JSON，避免损坏行导致整个统计查询失败。
// 使用 CASE 而非依赖 WHERE 条件的求值顺序，无效 JSON 按空数组处理。
private const val VALID_MESSAGES_JSON = "CASE WHEN json_valid(mn.messages) THEN mn.messages ELSE '[]' END"

// SQLite json_each() 展开 messages JSON 数组，json_extract() 提取 Token 字段并聚合
private val TOKEN_STATS_SQL = SimpleSQLiteQuery(
    "SELECT COUNT(*) AS totalMessages, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.promptTokens') AS INTEGER)), 0) AS promptTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.completionTokens') AS INTEGER)), 0) AS completionTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cachedTokens') AS INTEGER)), 0) AS cachedTokens " +
        "FROM message_node mn, json_each($VALID_MESSAGES_JSON) j"
)

suspend fun MessageNodeDAO.getTokenStats(): MessageTokenStats = getTokenStatsRaw(TOKEN_STATS_SQL)

// 按用户消息的 createdAt 字段（LocalDateTime ISO 字符串前10位即日期）统计每日消息数
suspend fun MessageNodeDAO.getMessageCountPerDay(startDate: String): List<MessageDayCount> =
    getMessageCountPerDayRaw(
        SimpleSQLiteQuery(
            "SELECT substr(json_extract(j.value, '$.createdAt'), 1, 10) AS day, " +
                "COUNT(*) AS count " +
                "FROM message_node mn, json_each($VALID_MESSAGES_JSON) j " +
                "WHERE json_extract(j.value, '$.role') = 'user' " +
                "AND json_extract(j.value, '$.createdAt') >= ? " +
                "GROUP BY day",
            arrayOf(startDate)
        )
    )


/**
 * One (day, conversation, model) bucket of aggregated token usage; prices are resolved
 * later in Kotlin via CostEngine. `reportedCostUsd` carries provider-reported per-message
 * costs (OpenRouter) and is exact when non-zero.
 */
data class MessageCostBucket(
    val day: String? = null,
    val conversationId: String? = null,
    val modelId: String? = null,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val cacheWrite1hTokens: Long = 0,
    val reportedCostUsd: Double = 0.0,
)

private const val COST_AGGREGATE_SELECT =
    "SELECT substr(json_extract(j.value, '$.createdAt'), 1, 10) AS day, " +
        "mn.conversation_id AS conversationId, " +
        "json_extract(j.value, '$.modelId') AS modelId, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.promptTokens') AS INTEGER)), 0) AS promptTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.completionTokens') AS INTEGER)), 0) AS completionTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cachedTokens') AS INTEGER)), 0) AS cachedTokens, " +
        // Cache-write tokens ride the same aggregate so cost accounting can
        // flag the write premium instead of reporting an exact-looking undercharge.
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cacheWriteTokens') AS INTEGER)), 0) AS cacheWriteTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cacheWrite1hTokens') AS INTEGER)), 0) AS cacheWrite1hTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cost') AS REAL)), 0) AS reportedCostUsd " +
        "FROM message_node mn, json_each($VALID_MESSAGES_JSON) j " +
        "WHERE json_extract(j.value, '$.usage') IS NOT NULL " +
        "AND json_extract(j.value, '$.createdAt') >= ? "

/** A tool call he approved, as its approval state reads inside the stored message JSON. */
internal const val APPROVED_TOOL_MARKER = "\"type\":\"approved\""

/** A tool call that did not run (his refusal among others), as it reads inside the stored JSON. */
internal const val DENIED_TOOL_MARKER = "\"type\":\"denied\""

/**
 * Memory plan 2.2 - the shown nodes of chats last changed in ([fromMs], [toMs]] that hold a
 * choice of his: more than one version (a regenerate, an edit, a reworded question), or a tool
 * call he approved or refused. Ordered by chat, then position.
 */
suspend fun MessageNodeDAO.sayDoCandidateNodes(fromMs: Long, toMs: Long): List<MessageNodeEntity> =
    getNodesRaw(
        SimpleSQLiteQuery(
            "SELECT mn.* FROM message_node mn JOIN conversationentity c ON c.id = mn.conversation_id " +
                "WHERE c.update_at > ? AND c.update_at <= ? AND mn.branch_owner IS NULL " +
                "AND (json_array_length($VALID_MESSAGES_JSON) > 1 " +
                "OR instr(mn.messages, ?) > 0 OR instr(mn.messages, ?) > 0) " +
                "ORDER BY mn.conversation_id ASC, mn.node_index ASC",
            arrayOf<Any>(fromMs, toMs, APPROVED_TOOL_MARKER, DENIED_TOOL_MARKER),
        )
    )

/** Token/cost buckets since [sinceDay] (ISO yyyy-MM-dd), grouped by day + conversation + model. */
suspend fun MessageNodeDAO.getCostAggregates(sinceDay: String): List<MessageCostBucket> =
    getCostAggregatesRaw(
        SimpleSQLiteQuery(
            COST_AGGREGATE_SELECT + "GROUP BY day, conversationId, modelId",
            arrayOf(sinceDay),
        )
    )

/** One day's assistant replies shown in chats, and how many of them were regenerated or edited. */
data class MessageRedoDay(
    val day: String? = null,
    val replies: Int = 0,
    val redone: Int = 0,
)

/**
 * Memory plan Batch 2 - per day since [sinceDay] (yyyy-MM-dd, the day the reply was first made):
 * assistant replies in the shown chat, and those with more than one version (a regenerate or an
 * edit adds one). Stashed branches are left out, so a reply counts once.
 */
suspend fun MessageNodeDAO.getRedoCountsPerDay(sinceDay: String): List<MessageRedoDay> =
    getRedoCountsPerDayRaw(
        SimpleSQLiteQuery(
            "SELECT substr(json_extract($VALID_NODE_MESSAGES, '$[0].createdAt'), 1, 10) AS day, " +
                "COUNT(*) AS replies, " +
                "SUM(CASE WHEN json_array_length($VALID_NODE_MESSAGES) > 1 THEN 1 ELSE 0 END) AS redone " +
                "FROM message_node mn " +
                "WHERE mn.branch_owner IS NULL " +
                "AND json_extract($VALID_NODE_MESSAGES, '$[0].role') = 'assistant' " +
                "AND json_extract($VALID_NODE_MESSAGES, '$[0].createdAt') >= ? " +
                "GROUP BY day",
            arrayOf(sinceDay),
        )
    )

// The node's versions as JSON; a damaged row reads as no versions instead of failing the query.
private const val VALID_NODE_MESSAGES = "(CASE WHEN json_valid(mn.messages) THEN mn.messages ELSE '[]' END)"
