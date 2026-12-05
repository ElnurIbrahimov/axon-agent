package me.rerere.rikkahub.data.ai.media

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MediaLedgerEntity
import me.rerere.rikkahub.data.repository.purgeConversationLinks
import me.rerere.rikkahub.data.sync.DatabaseBackup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Wave 2 (Z1-C m3): a deleted chat's paid media calls stay counted for the day's cap but lose the
 * chat's id: an incognito chat's id used to ride into every archive once the chat was gone and the
 * incognito scrub could no longer match it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MediaLedgerLinkTest {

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

    private fun links(): List<String?> = db.openHelper.readableDatabase.query("SELECT conversation_id FROM media_ledger ORDER BY id").use { c ->
        buildList { while (c.moveToNext()) add(if (c.isNull(0)) null else c.getString(0)) }
    }

    @Test
    fun `a deleted chat's paid calls stay counted without the chat`() = runBlocking {
        val dao = db.mediaLedgerDao()
        dao.insert(row("incognito-1", count = 2))
        dao.insert(row("his-chat"))

        purgeConversationLinks(db, "incognito-1")

        assertEquals(listOf(null, "his-chat"), links())
        assertEquals("still counted against the day's cap", 3, dao.countFor("image", "2026-12-05"))
    }

    @Test
    fun `the archive copy drops a link to a chat that no longer exists`() = runBlocking {
        db.mediaLedgerDao().insert(row("deleted-incognito-chat"))
        db.mediaLedgerDao().insert(row(null))

        DatabaseBackup.scrubEphemeral(db.openHelper.writableDatabase)

        assertEquals(listOf<String?>(null, null), links())
    }
}
