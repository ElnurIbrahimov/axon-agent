package me.rerere.rikkahub.data.db.dao

import android.database.Cursor
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Stats page reads every stored message in one pass ([getMessageStats]). It uses SQLite's JSON
 * functions, which the device's SQLite has and the JVM test runtime does not, so it is checked here,
 * including against the three separate queries it replaced (kept below, word for word).
 */
@RunWith(AndroidJUnit4::class)
class MessageNodeStatsTest {
    private lateinit var database: AppDatabase
    private lateinit var dao: MessageNodeDAO
    private var nodeIndex = 0

    @Before
    fun setUp() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
        ).openHelperFactory(RequerySQLiteOpenHelperFactory()).build()
        dao = database.messageNodeDao()
        database.conversationDao().insert(conversation("stats-test"))
        database.conversationDao().insert(conversation("stats-other"))
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun malformedRowsAreSkippedWhileValidMessagesAreAggregated() = runBlocking {
        insertMessages("""[{"role":"user"""")
        insertMessages(
            """[
                {"role":"user","createdAt":"2026-08-12T09:00:00"},
                {"role":"assistant","createdAt":"2026-08-12T09:01:00",
                 "usage":{"promptTokens":100,"completionTokens":40,"cachedTokens":20}},
                {"role":"user","createdAt":"2026-08-12T10:00:00"},
                {"role":"user","createdAt":"2026-08-13T09:00:00"},
                {"role":"user","createdAt":"2026-08-01T09:00:00"}
            ]""".trimIndent()
        )
        insertMessages("not json")
        insertMessages(
            """[{"role":"assistant","createdAt":"2026-08-13T09:01:00",
                 "usage":{"promptTokens":50,"completionTokens":10,"cachedTokens":5}}]"""
        )
        insertMessages("[]")

        val rows = dao.getMessageStats(activitySince = "2026-08-12", costSince = ALL_TIME)
        assertEquals(MessageTokenStats(6, 150, 50, 25), messageTokenStats(rows))
        assertEquals(
            mapOf("2026-08-12" to 2, "2026-08-13" to 1),
            messageCountPerDay(rows).associate { it.day to it.count },
        )
        assertEquals(5, dao.getNodesOfConversation("stats-test").size)
    }

    @Test
    fun onlyMalformedOrEmptyRowsProduceEmptyStats() = runBlocking {
        insertMessages("")
        insertMessages("[")
        insertMessages("not json")
        insertMessages("[]")

        val rows = dao.getMessageStats(activitySince = "2026-08-12", costSince = ALL_TIME)
        assertEquals(MessageTokenStats(), messageTokenStats(rows))
        assertEquals(emptyList<MessageDayCount>(), messageCountPerDay(rows))
        assertEquals(emptyList<MessageCostBucket>(), messageCostBuckets(rows))
    }

    @Test
    fun emptyDatabaseProducesEmptyStats() = runBlocking {
        val rows = dao.getMessageStats(activitySince = "2026-08-12", costSince = ALL_TIME)
        assertEquals(MessageTokenStats(), messageTokenStats(rows))
        assertEquals(emptyList<MessageDayCount>(), messageCountPerDay(rows))
    }

    @Test
    fun oneReadGivesTheSameNumbersAsTheThreeQueriesItReplaced() = runBlocking {
        insertMessages(
            """[
                {"role":"user","createdAt":"2026-08-12T00:00:00"},
                {"role":"assistant","createdAt":"2026-08-12T09:01:00","modelId":"m-1",
                 "usage":{"promptTokens":100,"completionTokens":40,"cachedTokens":20,"cacheWriteTokens":5,"cost":0.25}},
                {"role":"assistant","createdAt":"2026-08-12T09:02:00","modelId":"m-2",
                 "usage":{"promptTokens":10,"completionTokens":4}},
                {"role":"assistant","createdAt":"2026-08-12T09:03:00","modelId":"m-1",
                 "usage":{"promptTokens":1,"completionTokens":1,"cost":0.5}}
            ]""".trimIndent()
        )
        // A stashed version counts like the shown chat.
        insertMessages(
            """[{"role":"assistant","createdAt":"2026-08-13T10:00:00","modelId":"m-1",
                 "usage":{"promptTokens":7,"completionTokens":3,"cacheWrite1hTokens":2,"cost":0.5}}]""",
            branchOwner = "old-version",
        )
        insertMessages(
            """[
                {"role":"user","createdAt":"2026-08-11T23:59:59"},
                {"role":"user"},
                {"role":"assistant","modelId":"m-1","usage":{"promptTokens":11,"completionTokens":1}},
                {"role":"assistant","createdAt":"1969-12-31T23:00:00","modelId":"m-1",
                 "usage":{"promptTokens":13,"completionTokens":2}},
                {"role":"assistant","createdAt":"2026-08-12T12:00:00","modelId":"m-1",
                 "usage":{"promptTokens":"12","completionTokens":6,"cost":0.125}},
                {"role":"tool","createdAt":"2026-08-12T12:00:01"},
                {"role":"user","createdAt":"2026-08-13T08:00:00"}
            ]""".trimIndent(),
            conversationId = "stats-other",
        )
        insertMessages(
            """[{"role":"user","createdAt":"2026-08-13T09:00:00"},
                {"role":"assistant","createdAt":"2026-08-13T09:00:05","usage":{"promptTokens":3,"completionTokens":1}}]"""
        )
        insertMessages("not json")
        insertMessages("[")
        insertMessages("")
        insertMessages("[]")

        val rows = dao.getMessageStats(activitySince = "2026-08-12", costSince = ALL_TIME)

        val oldTotals = oldTokenStats()
        assertEquals(oldTotals, messageTokenStats(rows))
        assertEquals(MessageTokenStats(14, 157, 58, 20), oldTotals)

        val oldDays = oldMessageCountPerDay("2026-08-12")
        assertEquals(oldDays.sortedBy { it.day }, messageCountPerDay(rows).sortedBy { it.day })
        assertEquals(mapOf("2026-08-12" to 1, "2026-08-13" to 2), oldDays.associate { it.day to it.count })

        // Same buckets, same order: the page sums prices in this order.
        val oldBuckets = oldCostAggregates(ALL_TIME)
        assertEquals(oldBuckets, messageCostBuckets(rows))
        assertEquals(
            setOf(
                MessageCostBucket("2026-08-12", "stats-test", "m-1", 101, 41, 20, 5, 0, 0.75),
                MessageCostBucket("2026-08-12", "stats-test", "m-2", 10, 4),
                MessageCostBucket("2026-08-13", "stats-test", "m-1", 7, 3, 0, 0, 2, 0.5),
                MessageCostBucket("2026-08-12", "stats-other", "m-1", 12, 6, reportedCostUsd = 0.125),
                MessageCostBucket("2026-08-13", "stats-test", null, 3, 1),
            ),
            oldBuckets.toSet(),
        )
    }

    private fun conversation(id: String) = ConversationEntity(
        id = id,
        assistantId = "assistant",
        title = "Stats test",
        nodes = "[]",
        createAt = 0,
        updateAt = 0,
        chatSuggestions = "[]",
        isPinned = false,
    )

    private suspend fun insertMessages(
        messages: String,
        conversationId: String = "stats-test",
        branchOwner: String? = null,
    ) {
        val index = nodeIndex++
        dao.insert(
            MessageNodeEntity(
                id = "node-$index",
                conversationId = conversationId,
                nodeIndex = index,
                messages = messages,
                selectIndex = 0,
                branchOwner = branchOwner,
            )
        )
    }

    private fun <T> query(sql: String, vararg args: Any, row: (Cursor) -> T): List<T> =
        database.openHelper.readableDatabase.query(SimpleSQLiteQuery(sql, args)).use { cursor ->
            buildList<T> { while (cursor.moveToNext()) add(row(cursor)) }
        }

    private fun Cursor.stringOrNull(index: Int): String? = if (isNull(index)) null else getString(index)

    private fun oldTokenStats(): MessageTokenStats = query(OLD_TOKEN_STATS_SQL) { c ->
        MessageTokenStats(c.getInt(0), c.getLong(1), c.getLong(2), c.getLong(3))
    }.single()

    private fun oldMessageCountPerDay(startDate: String): List<MessageDayCount> =
        query(OLD_DAY_COUNT_SQL, startDate) { c -> MessageDayCount(c.getString(0), c.getInt(1)) }

    private fun oldCostAggregates(sinceDay: String): List<MessageCostBucket> =
        query(OLD_COST_SQL, sinceDay) { c ->
            MessageCostBucket(
                day = c.stringOrNull(0),
                conversationId = c.stringOrNull(1),
                modelId = c.stringOrNull(2),
                promptTokens = c.getLong(3),
                completionTokens = c.getLong(4),
                cachedTokens = c.getLong(5),
                cacheWriteTokens = c.getLong(6),
                cacheWrite1hTokens = c.getLong(7),
                reportedCostUsd = c.getDouble(8),
            )
        }

    private companion object {
        const val ALL_TIME = "1970-01-01"

        const val VALID = "CASE WHEN json_valid(mn.messages) THEN mn.messages ELSE '[]' END"

        const val OLD_TOKEN_STATS_SQL =
            "SELECT COUNT(*) AS totalMessages, " +
                "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.promptTokens') AS INTEGER)), 0) AS promptTokens, " +
                "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.completionTokens') AS INTEGER)), 0) AS completionTokens, " +
                "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cachedTokens') AS INTEGER)), 0) AS cachedTokens " +
                "FROM message_node mn, json_each($VALID) j"

        const val OLD_DAY_COUNT_SQL =
            "SELECT substr(json_extract(j.value, '$.createdAt'), 1, 10) AS day, " +
                "COUNT(*) AS count " +
                "FROM message_node mn, json_each($VALID) j " +
                "WHERE json_extract(j.value, '$.role') = 'user' " +
                "AND json_extract(j.value, '$.createdAt') >= ? " +
                "GROUP BY day"

        const val OLD_COST_SQL =
            "SELECT substr(json_extract(j.value, '$.createdAt'), 1, 10) AS day, " +
                "mn.conversation_id AS conversationId, " +
                "json_extract(j.value, '$.modelId') AS modelId, " +
                "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.promptTokens') AS INTEGER)), 0) AS promptTokens, " +
                "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.completionTokens') AS INTEGER)), 0) AS completionTokens, " +
                "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cachedTokens') AS INTEGER)), 0) AS cachedTokens, " +
                "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cacheWriteTokens') AS INTEGER)), 0) AS cacheWriteTokens, " +
                "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cacheWrite1hTokens') AS INTEGER)), 0) AS cacheWrite1hTokens, " +
                "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cost') AS REAL)), 0) AS reportedCostUsd " +
                "FROM message_node mn, json_each($VALID) j " +
                "WHERE json_extract(j.value, '$.usage') IS NOT NULL " +
                "AND json_extract(j.value, '$.createdAt') >= ? " +
                "GROUP BY day, conversationId, modelId"
    }
}
