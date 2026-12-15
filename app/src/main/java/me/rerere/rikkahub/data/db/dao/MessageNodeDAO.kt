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
    /**
     * Conversations whose NEWEST node still carries a Pending tool part:
     * the boot sweep used to scan only the newest 20 per assistant, leaving older wedged
     * conversations unable to accept a send. Only rows flagged has_pending_tool are read (the
     * flag is set on save from the serialized Pending state, PENDING_TOOL_JSON_MARKER), so a
     * chat start or stop no longer reads every message the phone holds.
     */
    @Query(
        "SELECT DISTINCT mn.conversation_id FROM message_node mn " +
            "WHERE mn.has_pending_tool = 1 AND mn.branch_owner IS NULL " +
            "AND mn.node_index = (SELECT MAX(m2.node_index) FROM message_node m2 WHERE m2.conversation_id = mn.conversation_id AND m2.branch_owner IS NULL)"
    )
    suspend fun conversationIdsWithPendingTool(): List<String>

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
    /** See [getMessageStats]. */
    @RawQuery
    suspend fun getMessageStatsRaw(query: SupportSQLiteQuery): List<MessageStatsRow>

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

/**
 * What the Stats page needs from the stored messages, for one (day, chat, model) group: one pass
 * over message_node gives the totals ([messageTokenStats]), his messages per day
 * ([messageCountPerDay]) and the cost buckets ([messageCostBuckets]), which used to take three
 * passes that each parsed every message. `day` is the first 10 characters of createdAt.
 */
data class MessageStatsRow(
    val day: String? = null,
    val conversationId: String? = null,
    val modelId: String? = null,
    /** Every message in the group: any role, every version, stashed ones too. */
    val messageCount: Int = 0,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
    /** His messages made on or after the first day of the activity map. */
    val userMessagesInWindow: Int = 0,
    /** Messages carrying usage, made on or after the first cost day; none means no cost bucket. */
    val usageMessages: Int = 0,
    val usagePromptTokens: Long = 0,
    val usageCompletionTokens: Long = 0,
    val usageCachedTokens: Long = 0,
    val usageCacheWriteTokens: Long = 0,
    val usageCacheWrite1hTokens: Long = 0,
    val usageReportedCostUsd: Double = 0.0,
)

// A message counted in a cost bucket: it carries usage and was made on or after the cost start (?2).
private const val USAGE_SINCE =
    "json_extract(j.value, '$.usage') IS NOT NULL AND json_extract(j.value, '$.createdAt') >= ?2"

private fun usageSum(field: String, type: String = "INTEGER") =
    "COALESCE(SUM(CASE WHEN $USAGE_SINCE THEN CAST(json_extract(j.value, '$.usage.$field') AS $type) END), 0)"

// SQLite json_each() 展开 messages JSON 数组，json_extract() 提取字段，按 (day, conversation, model) 一次聚合
private val MESSAGE_STATS_SQL =
    "SELECT substr(json_extract(j.value, '$.createdAt'), 1, 10) AS day, " +
        "mn.conversation_id AS conversationId, " +
        "json_extract(j.value, '$.modelId') AS modelId, " +
        "COUNT(*) AS messageCount, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.promptTokens') AS INTEGER)), 0) AS promptTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.completionTokens') AS INTEGER)), 0) AS completionTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cachedTokens') AS INTEGER)), 0) AS cachedTokens, " +
        "SUM(CASE WHEN json_extract(j.value, '$.role') = 'user' " +
        "AND json_extract(j.value, '$.createdAt') >= ?1 THEN 1 ELSE 0 END) AS userMessagesInWindow, " +
        "SUM(CASE WHEN $USAGE_SINCE THEN 1 ELSE 0 END) AS usageMessages, " +
        "${usageSum("promptTokens")} AS usagePromptTokens, " +
        "${usageSum("completionTokens")} AS usageCompletionTokens, " +
        "${usageSum("cachedTokens")} AS usageCachedTokens, " +
        // Cache-write tokens ride the same aggregate so cost accounting can
        // flag the write premium instead of reporting an exact-looking undercharge.
        "${usageSum("cacheWriteTokens")} AS usageCacheWriteTokens, " +
        "${usageSum("cacheWrite1hTokens")} AS usageCacheWrite1hTokens, " +
        "${usageSum("cost", "REAL")} AS usageReportedCostUsd " +
        "FROM message_node mn, json_each($VALID_MESSAGES_JSON) j " +
        "GROUP BY day, conversationId, modelId"

/**
 * One pass over every stored message, grouped by (day, chat, model). [activitySince] is the first
 * day of the activity map and [costSince] the first day counted in cost buckets (yyyy-MM-dd, compared
 * with the message's whole createdAt).
 */
suspend fun MessageNodeDAO.getMessageStats(activitySince: String, costSince: String): List<MessageStatsRow> =
    getMessageStatsRaw(SimpleSQLiteQuery(MESSAGE_STATS_SQL, arrayOf<Any>(activitySince, costSince)))

/** Every stored message and its tokens: all roles, versions and dates. */
fun messageTokenStats(rows: List<MessageStatsRow>): MessageTokenStats = MessageTokenStats(
    totalMessages = rows.sumOf { it.messageCount },
    promptTokens = rows.sumOf { it.promptTokens },
    completionTokens = rows.sumOf { it.completionTokens },
    cachedTokens = rows.sumOf { it.cachedTokens },
)

/** His messages per day since the first day of the activity map; days without one are left out. */
fun messageCountPerDay(rows: List<MessageStatsRow>): List<MessageDayCount> =
    rows.filter { it.userMessagesInWindow > 0 }
        .groupBy { it.day }
        .mapNotNull { (day, group) -> day?.let { MessageDayCount(it, group.sumOf { row -> row.userMessagesInWindow }) } }

/** The cost buckets: the groups holding a message with usage since the cost start, in query order. */
fun messageCostBuckets(rows: List<MessageStatsRow>): List<MessageCostBucket> =
    rows.filter { it.usageMessages > 0 }.map { row ->
        MessageCostBucket(
            day = row.day,
            conversationId = row.conversationId,
            modelId = row.modelId,
            promptTokens = row.usagePromptTokens,
            completionTokens = row.usageCompletionTokens,
            cachedTokens = row.usageCachedTokens,
            cacheWriteTokens = row.usageCacheWriteTokens,
            cacheWrite1hTokens = row.usageCacheWrite1hTokens,
            reportedCostUsd = row.usageReportedCostUsd,
        )
    }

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
