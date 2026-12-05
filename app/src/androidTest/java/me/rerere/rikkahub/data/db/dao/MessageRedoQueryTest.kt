package me.rerere.rikkahub.data.db.dao

import androidx.room.Room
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
 * Memory plan 2.4 - the weekly "how often you redo my replies" line counts shown assistant replies
 * per day and those with more than one version. The query uses SQLite's JSON functions, which the
 * device's SQLite has and the JVM test runtime does not, so it is checked here.
 */
@RunWith(AndroidJUnit4::class)
class MessageRedoQueryTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            AppDatabase::class.java,
        ).openHelperFactory(RequerySQLiteOpenHelperFactory()).build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun redoQueryCountsShownAssistantRepliesAndThoseWithMoreThanOneVersion() = runBlocking {
        db.conversationDao().insert(
            ConversationEntity(
                id = "c1", assistantId = "a1", title = "c1", nodes = "[]",
                createAt = 1_000L, updateAt = 1_000L, chatSuggestions = "[]", isPinned = false,
            ),
        )
        fun versions(role: String, at: String, count: Int) =
            (1..count).joinToString(",", "[", "]") { """{"role":"$role","createdAt":"$at"}""" }
        fun node(id: String, index: Int, messages: String, branchOwner: String? = null) =
            MessageNodeEntity(id = id, conversationId = "c1", nodeIndex = index, messages = messages, selectIndex = 0, branchOwner = branchOwner)
        db.messageNodeDao().insertAll(
            listOf(
                node("a1", 1, versions("assistant", "2026-11-17T10:00:00", 1)),
                node("a2", 3, versions("assistant", "2026-11-17T11:00:00", 2)),
                node("u1", 2, versions("user", "2026-11-17T10:59:00", 2)),
                node("s1", 3, versions("assistant", "2026-11-17T12:00:00", 3), branchOwner = "old-version"),
                node("old", 5, versions("assistant", "2026-09-01T09:00:00", 2)),
                node("bad", 6, "not json"),
                node("a3", 7, versions("assistant", "2026-11-18T08:00:00", 1)),
            ),
        )

        val days = db.messageNodeDao().getRedoCountsPerDay("2026-09-28").sortedBy { it.day }

        assertEquals(
            listOf(MessageRedoDay("2026-11-17", replies = 2, redone = 1), MessageRedoDay("2026-11-18", replies = 1, redone = 0)),
            days,
        )
    }
}
