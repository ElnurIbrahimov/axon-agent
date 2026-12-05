package me.rerere.rikkahub.data.commitments

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.CommitmentDao
import me.rerere.rikkahub.data.db.entity.CommitmentEntity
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

/**
 * Wave 2, extraction merge race: extraction reads the live ledger, then merges a re-stated promise
 * into the row it matched. He can tap Done, Drop or Snooze, or delete the row, in between; the merge
 * used to write the whole stale row back (status open, his snooze time gone, a deleted row back).
 * Real in-memory Room: the guard is the UPDATE's own WHERE.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CommitmentMergeRaceTest {

    private lateinit var db: AppDatabase
    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000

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

    /** The real DAO, with [between] run right after extraction has read the live ledger. */
    private class RacingDao(private val real: CommitmentDao, private val between: suspend () -> Unit) : CommitmentDao by real {
        override suspend fun activeOnce(): List<CommitmentEntity> = real.activeOnce().also { between() }
    }

    private class Armed : CommitmentAlarms {
        val armed = mutableListOf<String>()
        override fun arm(id: String, dueAt: Long, guessed: Boolean?) {
            armed += id
        }
        override fun cancel(id: String) = Unit
    }

    /** "Call Ilqar" said again with its day: the merge would fill in the due time. */
    private val restated = listOf(CommitmentDraft("call Ilqar", dueAt = now + day))

    @Test
    fun `a Done made between the read and the merge survives`() = runBlocking {
        val plain = CommitmentStore(db.commitmentDao())
        val id = plain.add("Call Ilqar", nowMs = now - day)
        val alarms = Armed()
        val racing = CommitmentStore(RacingDao(db.commitmentDao()) { plain.setStatus(id, CommitmentStatus.DONE, nowMs = now - 1) }, dueAlarms = alarms)

        racing.addDrafts(restated, sourceConversationId = "c1", nowMs = now)

        val row = db.commitmentDao().get(id)!!
        assertEquals("his Done stands", CommitmentStatus.DONE, row.status)
        assertNull("the closed row gets no due time", row.dueAt)
        assertTrue("a closed row never rings", alarms.armed.isEmpty())
    }

    @Test
    fun `a Snooze made between the read and the merge keeps its time`() = runBlocking {
        val plain = CommitmentStore(db.commitmentDao())
        val id = plain.add("Call Ilqar", nowMs = now - day)
        val snoozedTo = now + 3 * 60 * 60 * 1000L
        val racing = CommitmentStore(RacingDao(db.commitmentDao()) { plain.snooze(id, snoozedTo, nowMs = now - 1) })

        racing.addDrafts(restated, sourceConversationId = "c1", nowMs = now)

        val row = db.commitmentDao().get(id)!!
        assertEquals(CommitmentStatus.SNOOZED, row.status)
        assertEquals(snoozedTo, row.dueAt)
    }

    @Test
    fun `a row deleted between the read and the merge stays deleted`() = runBlocking {
        val plain = CommitmentStore(db.commitmentDao())
        val id = plain.add("Call Ilqar", nowMs = now - day)
        val racing = CommitmentStore(RacingDao(db.commitmentDao()) { plain.delete(id) })

        racing.addDrafts(restated, sourceConversationId = "c1", nowMs = now)

        assertNull("never resurrected", db.commitmentDao().get(id))
        assertEquals("and no fresh copy either", emptyList<CommitmentEntity>(), db.commitmentDao().activeOnce())
    }

    /** Wave 4 (merge text): his own edit between the read and the merge is not written over. */
    @Test
    fun `his edit between the read and the merge survives`() = runBlocking {
        val plain = CommitmentStore(db.commitmentDao())
        val id = plain.add("Call Ilqar", nowMs = now - day)
        val racing = CommitmentStore(RacingDao(db.commitmentDao()) {
            db.commitmentDao().upsert(db.commitmentDao().get(id)!!.copy(text = "Call Ilqar about the dataset", updatedAt = now - 1))
        })

        racing.addDrafts(listOf(CommitmentDraft("call Ilqar.", dueAt = now + day)), sourceConversationId = "c1", nowMs = now)

        val row = db.commitmentDao().get(id)!!
        assertEquals("Call Ilqar about the dataset", row.text)
        assertEquals("the missing day still fills in", now + day, row.dueAt)
    }

    /** Wave 6 (merge text): a shorter edit of his in the window stands too; only an untouched row takes the draft. */
    @Test
    fun `his shorter edit between the read and the merge survives`() = runBlocking {
        val plain = CommitmentStore(db.commitmentDao())
        val id = plain.add("Call Ilqar about the dataset", nowMs = now - day)
        val racing = CommitmentStore(RacingDao(db.commitmentDao()) {
            db.commitmentDao().upsert(db.commitmentDao().get(id)!!.copy(text = "Call Ilqar", updatedAt = now - 1))
        })

        racing.addDrafts(listOf(CommitmentDraft("call Ilqar about the dataset today", dueAt = now + day)), sourceConversationId = "c1", nowMs = now)

        val row = db.commitmentDao().get(id)!!
        assertEquals("Call Ilqar", row.text)
        assertEquals("the missing day still fills in", now + day, row.dueAt)
    }

    @Test
    fun `an open row still takes the richer text and the missing day`() = runBlocking {
        val alarms = Armed()
        val store = CommitmentStore(db.commitmentDao(), dueAlarms = alarms)
        val id = store.add("Call Ilqar", nowMs = now - day)

        store.addDrafts(listOf(CommitmentDraft("call Ilqar.", dueAt = now + day)), sourceConversationId = "c1", nowMs = now)

        val row = db.commitmentDao().get(id)!!
        assertEquals(CommitmentStatus.OPEN, row.status)
        assertEquals("call Ilqar.", row.text)
        assertEquals(now + day, row.dueAt)
        assertEquals("c1", row.sourceConversationId)
        assertEquals(listOf(id), alarms.armed)
    }
}
