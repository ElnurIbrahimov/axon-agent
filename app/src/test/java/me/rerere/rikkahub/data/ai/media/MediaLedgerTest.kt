package me.rerere.rikkahub.data.ai.media

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.MediaLedgerDao
import me.rerere.rikkahub.data.db.entity.MediaLedgerEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate

/**
 * X10: paid media he can see and cap. Each paid image, video or song is kept in the v65
 * media_ledger table (it outlives the session and a restart); the approval card says which paid
 * one of the day this is; his daily cap refuses the next call before it spends.
 * Fix round 1: the cap is checked and a row reserved in one step (m4); 0 allows none (m5); a
 * ledger that fails never stops or fails the paid call (m6).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MediaLedgerTest {

    private lateinit var db: AppDatabase
    private val caps = mutableMapOf<String, Int>()
    private val capsOf = MediaCaps { kind -> caps[kind] }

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

    /** A call that spends: hold before, settle after with what it produced. */
    private suspend fun MediaLedger.spend(kind: String, n: Int = 1, service: String = "svc"): MediaHold {
        val hold = hold("chat-1", kind, n)
        if (hold is MediaHold.Held) settle(hold, n, service)
        return hold
    }

    @Test
    fun `paid calls persist by day and kind`() = runBlocking {
        MediaLedger(db.mediaLedgerDao(), capsOf).apply {
            spend("video")
            spend("video")
            spend("image", 2)
            spend("edit", 1)
        }
        // A fresh ledger (after a restart) reads the same day from the table.
        val again = MediaLedger(db.mediaLedgerDao(), capsOf)
        assertEquals(2, again.todayCount("video"))
        assertEquals("an edit is a paid image too", 3, again.todayCount("image"))
        assertEquals(0, again.todayCount("music"))
    }

    @Test
    fun `the cap refuses the next call`() = runBlocking {
        val ledger = MediaLedger(db.mediaLedgerDao(), capsOf)
        caps["video"] = 2
        assertTrue(ledger.spend("video") is MediaHold.Held)
        assertTrue("the 2nd of 2 still fits", ledger.spend("video") is MediaHold.Held)
        val refusal = ledger.hold("chat-1", "video", 1)
        assertTrue("$refusal", refusal is MediaHold.Refused && refusal.reason.contains("Daily cap reached") && refusal.reason.contains("2 videos"))
        caps["image"] = 3
        assertTrue(ledger.hold("chat-1", "image", 4) is MediaHold.Refused)
        assertNull("no cap, no limit", ledger.capRefusal("music", 50))
    }

    @Test
    fun `m5, a cap of 0 allows none`() = runBlocking {
        caps["music"] = 0
        val hold = MediaLedger(db.mediaLedgerDao(), capsOf).hold("chat-1", "music", 1)
        assertTrue("$hold", hold is MediaHold.Refused && hold.reason.contains("0 songs"))
    }

    @Test
    fun `m4, two calls at once under a cap of 1, one runs and one is refused`() = runBlocking {
        caps["video"] = 1
        val ledger = MediaLedger(db.mediaLedgerDao(), capsOf)
        val holds = (1..2).map { async(Dispatchers.Default) { ledger.hold("chat-$it", "video", 1) } }.awaitAll()
        assertEquals(1, holds.count { it is MediaHold.Held })
        assertEquals(1, holds.count { it is MediaHold.Refused })
        assertEquals("the reserved row counts before the call spends", "2nd paid video today", MediaLedger.approvalNote("generate_video"))
    }

    @Test
    fun `m4, a call that made nothing gives its slot back`() = runBlocking {
        caps["video"] = 1
        val ledger = MediaLedger(db.mediaLedgerDao(), capsOf)
        val hold = ledger.hold("chat-1", "video", 1) as MediaHold.Held
        ledger.settle(hold, produced = 0, service = "MiniMax")
        assertEquals(0, ledger.todayCount("video"))
        assertTrue(ledger.hold("chat-1", "video", 1) is MediaHold.Held)
    }

    @Test
    fun `m6, a ledger that fails never stops or fails the paid call`() = runBlocking {
        val broken = object : MediaLedgerDao {
            override suspend fun insert(row: MediaLedgerEntity): Long = error("disk full")
            override suspend fun countFor(kind: String, day: String): Int = error("disk full")
            override suspend fun delete(id: Long): Unit = error("disk full")
            override suspend fun settle(id: Long, count: Int, service: String): Unit = error("disk full")
            override suspend fun clearConversation(conversationId: String): Int = error("disk full")
            override suspend fun pruneBefore(beforeDay: String): Int = error("disk full")
        }
        val ledger = MediaLedger(broken, capsOf)
        val hold = ledger.hold("chat-1", "image", 1)
        assertTrue("the call goes ahead, unrecorded: $hold", hold is MediaHold.Held && hold.rowId == null)
        ledger.settle(hold as MediaHold.Held, produced = 1, service = "FLUX")
    }

    @Test
    fun `fix round 2, N5, a reserved row keeps its id when reading the day's count fails`() = runBlocking {
        val real = db.mediaLedgerDao()
        // Inserting works, reading the day's counts (the card's refresh) fails.
        val flaky = object : MediaLedgerDao by real {
            override suspend fun countFor(kind: String, day: String): Int = error("disk busy")
        }
        val ledger = MediaLedger(flaky, capsOf)
        val hold = ledger.hold("chat-1", "video", 1)
        assertTrue("the reserved row is kept: $hold", hold is MediaHold.Held && hold.rowId != null)
        ledger.settle(hold as MediaHold.Held, produced = 0, service = "MiniMax")
        assertEquals("a call that made nothing gives the slot back, no phantom count", 0, real.countFor("video", LocalDate.now().toString()))
    }

    @Test
    fun `carry-over NEW-2, a call stopped while its row is written leaves no count behind`() = runBlocking {
        val real = db.mediaLedgerDao()
        val written = CompletableDeferred<Unit>()
        val finishInsert = CompletableDeferred<Unit>()
        // Like Room: the row commits on its own thread, then the caller's resume can be cancelled.
        val slow = object : MediaLedgerDao by real {
            override suspend fun insert(row: MediaLedgerEntity): Long {
                val id = real.insert(row)
                written.complete(Unit)
                finishInsert.await()
                return id
            }

            override suspend fun countFor(kind: String, day: String): Int {
                yield()
                return real.countFor(kind, day)
            }
        }
        val ledger = MediaLedger(slow, capsOf)
        val call = launch { ledger.hold("chat-1", "video", 1) }
        written.await()
        call.cancel()
        finishInsert.complete(Unit)
        call.join()
        assertEquals("the stopped call's row goes", 0, real.countFor("video", LocalDate.now().toString()))
    }

    @Test
    fun `the approval card says which paid one of the day this is`() = runBlocking {
        val ledger = MediaLedger(db.mediaLedgerDao(), capsOf)
        ledger.spend("video")
        ledger.spend("video")
        assertEquals("3rd paid video today", MediaLedger.approvalNote("generate_video"))
        ledger.refresh()
        assertEquals("1st paid song today", MediaLedger.approvalNote("generate_music"))
        assertEquals("tomorrow starts again", "1st paid video today", MediaLedger.approvalNote("generate_video", LocalDate.now().plusDays(1)))
        assertNull(MediaLedger.approvalNote("web_search"))
        assertEquals("11th", MediaLedger.ordinal(11))
        assertEquals("22nd", MediaLedger.ordinal(22))
    }
}
