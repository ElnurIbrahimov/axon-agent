package me.rerere.rikkahub.data.db

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The room board links a claimed task to the background run working on it (run_id), and a run's
 * late answer settles the task only while that link holds. A manual claim and a drop kept the old
 * link, and settleRun did not check the status, so an old run could close a task someone else had
 * re-claimed, or bring a dropped task back as done.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RoomTaskRunIdRobolectricTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        runBlocking {
            db.roomTaskDao().upsert(
                RoomTaskEntity(id = "t1", conversationId = "c1", title = "task", status = "open", createdAtMs = 1, updatedAtMs = 1),
            )
        }
    }

    @After
    fun tearDown() = db.close()

    private val dao get() = db.roomTaskDao()

    @Test
    fun `a manual claim does not inherit an old run`() = runBlocking {
        dao.claimForRun("t1", "alice", "run-1", now = 10, leaseUntil = 100)
        dao.block("t1", "alice", "waiting", now = 20)

        dao.claim("t1", "bob", now = 30, leaseUntil = 130)

        assertNull(dao.byId("t1")!!.runId)
        assertEquals(0, dao.settleRun("t1", "run-1", "done", "old answer", null, now = 40))
        assertEquals("claimed", dao.byId("t1")!!.status)
    }

    @Test
    fun `a dropped task stays dropped when its old run answers`() = runBlocking {
        dao.claimForRun("t1", "alice", "run-1", now = 10, leaseUntil = 100)
        dao.drop("t1", now = 20)

        assertNull(dao.byId("t1")!!.runId)
        assertEquals(0, dao.settleRun("t1", "run-1", "done", "late answer", null, now = 30))
        assertEquals("dropped", dao.byId("t1")!!.status)
    }

    @Test
    fun `B7 fix - a run attaches only to its holder's claim with none yet, with a lease for the run`() = runBlocking {
        assertEquals("an open task: no claim to attach to", 0, dao.attachRunToOwnClaim("t1", "alice", "run-1", now = 10, leaseUntil = 2_000))
        assertEquals(0, dao.attachRun("t1", "run-1", now = 10))
        dao.claim("t1", "alice", now = 10, leaseUntil = 100)
        assertEquals("somebody else's claim", 0, dao.attachRunToOwnClaim("t1", "bob", "run-1", now = 20, leaseUntil = 2_000))
        assertEquals(1, dao.attachRunToOwnClaim("t1", "alice", "run-1", now = 20, leaseUntil = 2_000))
        assertEquals(2_000L, dao.byId("t1")!!.leaseUntilMs)
        assertEquals("it has a run already", 0, dao.attachRunToOwnClaim("t1", "alice", "run-2", now = 30, leaseUntil = 3_000))
        assertEquals("run-1", dao.byId("t1")!!.runId)
    }

    @Test
    fun `a run settles only a task it still has claimed`() = runBlocking {
        dao.claimForRun("t1", "alice", "run-1", now = 10, leaseUntil = 100)
        dao.block("t1", "alice", "waiting on input", now = 20)

        assertEquals(0, dao.settleRun("t1", "run-1", "done", "answer", null, now = 30))
        assertEquals("blocked", dao.byId("t1")!!.status)
    }
}
