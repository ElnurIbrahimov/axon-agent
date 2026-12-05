package me.rerere.rikkahub.data.ai.media

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MediaLedgerEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate

/**
 * Wave 2 (Z1-C m4): the paid media ledger was never pruned; rows older than 90 days now go (the
 * daily caps read today's rows only).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MediaLedgerPruneTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun row(conversationId: String?, day: String = "2026-12-05", count: Int = 1) =
        MediaLedgerEntity(conversationId = conversationId, kind = "image", service = "openai", count = count, day = day, atMs = 1)

    @Test
    fun `ninety days of paid calls are kept`() = runBlocking {
        val dao = db.mediaLedgerDao()
        dao.insert(row(null, day = "2026-08-01"))
        dao.insert(row(null, day = "2026-09-10"))
        dao.insert(row(null, day = "2026-12-05"))

        assertEquals(1, pruneMediaLedger(dao, LocalDate.parse("2026-12-05")))

        val days = db.openHelper.readableDatabase.query("SELECT day FROM media_ledger ORDER BY day").use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        assertEquals(listOf("2026-09-10", "2026-12-05"), days)
    }
}
