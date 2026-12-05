package me.rerere.rikkahub.data.db.dao

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MessageEmbeddingEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ten-lens 2026-10-12 (improvement I2.3) - the semantic-search window keys on the MESSAGE's
 * timestamp (message_at), falling back to the embedding refresh time for legacy rows
 * (pre-column rows and the repair backfill, which only knows the conversation's time).
 */
@RunWith(AndroidJUnit4::class)
class MessageEmbeddingWindowTest {

    private lateinit var database: AppDatabase

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
        ).openHelperFactory(RequerySQLiteOpenHelperFactory()).build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    private fun row(id: String, messageAt: Long?, updatedAt: Long) = MessageEmbeddingEntity(
        messageId = id,
        conversationId = "c1",
        model = "model-a",
        textHash = "hash-$id",
        vector = ByteArray(4),
        updatedAt = updatedAt,
        messageAt = messageAt,
        // Every writer stores the serving window time (messageAt ?: now); the query keys on it.
        effectiveAt = messageAt ?: updatedAt,
    )

    @Test
    fun windowKeysOnMessageTimeWithUpdatedAtFallback() = runBlocking {
        val now = System.currentTimeMillis()
        val day = 86_400_000L
        val old = now - 120 * day

        database.messageEmbeddingDao().upsertAll(
            listOf(
                // Recent message, recent row: included either way.
                row("recent", messageAt = now - day, updatedAt = now),
                // OLD message whose row was (re)written recently: must be EXCLUDED - this is
                // exactly the backfill/refresh distortion the fix removes.
                row("old-message-recent-row", messageAt = old, updatedAt = now),
                // Legacy row without message_at, recently refreshed: rides the fallback.
                row("legacy-null", messageAt = null, updatedAt = now - day),
                // Legacy row without message_at and old: excluded via the fallback.
                row("legacy-null-old", messageAt = null, updatedAt = old),
            )
        )

        val ids = database.messageEmbeddingDao()
            .since(since = now - 90 * day, model = "model-a", limit = 100)
            .map { it.messageId }
            .toSet()

        assertEquals(setOf("recent", "legacy-null"), ids)
    }

    @Test
    fun deleteOlderThanDropsEverythingTheServingQueryCannotServe() = runBlocking {
        // L03-01 - the sweep now mirrors the serving predicate (COALESCE(message_at,
        // updated_at)): a pre-v48 row with NULL message_at and a stale updated_at can never
        // be served by search and must be reclaimed like any other out-of-window row.
        val now = System.currentTimeMillis()
        val day = 86_400_000L
        val cutoff = now - 90 * day
        database.messageEmbeddingDao().upsertAll(
            listOf(
                row("in-window", messageAt = now - day, updatedAt = now),
                row("past-window", messageAt = now - 200 * day, updatedAt = now),
                row("legacy-null-old", messageAt = null, updatedAt = now - 300 * day),
                row("legacy-null-recent", messageAt = null, updatedAt = now - day),
            ),
        )

        val pruned = database.messageEmbeddingDao().deleteOlderThan(cutoff)

        assertEquals(2, pruned)
        val remaining = database.messageEmbeddingDao().byMessageIds(
            listOf("in-window", "past-window", "legacy-null-old", "legacy-null-recent"),
        ).map { it.messageId }.toSet()
        assertEquals(setOf("in-window", "legacy-null-recent"), remaining)
    }
}
