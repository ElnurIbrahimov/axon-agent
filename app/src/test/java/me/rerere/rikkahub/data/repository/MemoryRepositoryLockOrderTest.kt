package me.rerere.rikkahub.data.repository

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * addMemory and resolveConflict opened a database transaction and then waited for the write
 * lock, while updateContent and deleteMemory held the write lock and then waited for the
 * database. Two overlapping calls each held what the other needed, and every later memory
 * write queued behind them for good. Real in-memory database; one call is parked while it holds
 * the lock so the other can take its transaction first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MemoryRepositoryLockOrderTest {

    private lateinit var db: AppDatabase
    private var deadlocked = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Parks the next call to [parkOn] until [gate] opens, reporting [parked] once it holds the lock. */
    private class ParkingDao(private val real: MemoryDAO) : MemoryDAO by real {
        @Volatile var parkOn: String? = null
        val parked = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        private suspend fun maybePark(name: String) {
            if (parkOn == name) {
                parkOn = null
                parked.complete(Unit)
                gate.await()
            }
        }

        override suspend fun getMemoryById(id: Int): MemoryEntity? {
            maybePark("getMemoryById")
            return real.getMemoryById(id)
        }

        override suspend fun deleteMemoryWithRevision(
            id: Int,
            deletedAt: Long,
            reason: me.rerere.rikkahub.data.db.entity.MemoryTrashReason,
        ): Boolean {
            maybePark("deleteMemoryWithRevision")
            return real.deleteMemoryWithRevision(id, deletedAt, reason)
        }
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java).build()
    }

    @After
    fun tearDown() {
        // A deadlocked transaction never releases the connection; closing would hang the JVM.
        if (!deadlocked) db.close()
    }

    private suspend fun bothFinish(vararg calls: kotlinx.coroutines.Deferred<*>): Boolean =
        (withTimeoutOrNull(10_000) { calls.forEach { it.await() }; true } ?: false).also { deadlocked = !it }

    @Test
    fun `an edit holding the lock and an add in a transaction both finish`() = runBlocking {
        val dao = ParkingDao(db.memoryDao())
        val repo = MemoryRepository(dao, database = db)
        val first = repo.addMemory("assistant-a", "first fact")

        dao.parkOn = "getMemoryById"
        val edit = scope.async { repo.updateContent(first.id, "first fact, edited") }
        dao.parked.await()
        val add = scope.async { repo.addMemory("assistant-a", "second fact") }
        delay(500)
        dao.gate.complete(Unit)

        assertTrue("updateContent and addMemory deadlocked", bothFinish(edit, add))
    }

    @Test
    fun `a delete holding the lock and a conflict resolution both finish`() = runBlocking {
        val dao = ParkingDao(db.memoryDao())
        val repo = MemoryRepository(dao, database = db)
        val survivor = repo.addMemory("assistant-a", "lives in Baku")
        val loser = repo.addMemory("assistant-a", "lives in Ganja")
        val other = repo.addMemory("assistant-a", "unrelated fact")

        dao.parkOn = "deleteMemoryWithRevision"
        val delete = scope.async { repo.deleteMemory(other.id) }
        dao.parked.await()
        val resolve = scope.async { repo.resolveConflict(survivor.id, loser.id, "moved from Ganja to Baku") }
        delay(500)
        dao.gate.complete(Unit)

        assertTrue("deleteMemory and resolveConflict deadlocked", bothFinish(delete, resolve))
    }

    @Test
    fun `a delete waits for the edit that holds the lock`() = runBlocking {
        val dao = ParkingDao(db.memoryDao())
        val repo = MemoryRepository(dao, database = db)
        val row = repo.addMemory("assistant-a", "User lives in Baku")

        dao.parkOn = "getMemoryById"
        val edit = scope.async { repo.updateContent(row.id, "User lives in Ganja") }
        dao.parked.await()
        val delete = scope.async { repo.deleteMemory(row.id) }
        delay(500)
        assertFalse("deleted under an edit that still held the lock", delete.isCompleted)
        dao.gate.complete(Unit)

        assertTrue("updateContent and deleteMemory deadlocked", bothFinish(edit, delete))
        assertEquals("the edit's text is what went to the bin", "User lives in Ganja", repo.recentlyDeleted("assistant-a").single().content)
    }

    @Test
    fun `a delete that rewrites the profile does not wait for its own lock`() = runBlocking {
        val repo = MemoryRepository(db.memoryDao(), database = db)
        val row = repo.addMemory("assistant-a", "User is moving to Munich")
        repo.setUserProfile("assistant-a", "Lives in Baku. Moving to Munich.")
        val delete = scope.async { repo.deleteMemory(row.id) }
        assertTrue("deleteMemory waited for itself", bothFinish(delete))
        val restore = scope.async { repo.restoreFromTrash(repo.recentlyDeleted("assistant-a").single().id) }
        assertTrue("the restore waited for itself", bothFinish(restore))
    }
}
