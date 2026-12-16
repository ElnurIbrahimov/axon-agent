package me.rerere.rikkahub.room

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit/2026-10-29 room-5 - the ordering that makes a claim mean work actually ran.
 *
 * The cases worth pinning are the failure ones: a run that cannot start must not leave the task
 * parked, and a run that lapses must not be able to close a task somebody else now owns.
 */
class RoomDelegationTest {

    private val conversation = "conv-1"
    private val member = "member-a"
    private var now = 1_000_000L
    private val dao = RoomTaskFakeDao()
    private val store = RoomTaskStore(dao = dao, nowMs = { now }, newId = { "task-${dao.rows.size + 1}" })
    private val delegation = RoomDelegation(store, newRunId = { "run-provisional" })

    private fun add(): String = runBlocking { store.add(conversation, "do the work")!! }

    @Test
    fun `the claim exists before the worker starts`() = runBlocking {
        val id = add()
        var ownerWhenStarted: String? = "unset"
        var statusWhenStarted: String? = "unset"
        val ok = delegation.delegate(id, member) { runId ->
            ownerWhenStarted = dao.rows[id]!!.ownerMember
            statusWhenStarted = dao.rows[id]!!.status
            assertEquals("the claim must already name the run", runId, dao.rows[id]!!.runId)
            "run-1"
        }
        assertTrue(ok)
        assertEquals(member, ownerWhenStarted)
        assertEquals(RoomTaskEntity.Status.CLAIMED.wire, statusWhenStarted)
        assertEquals("the row follows the engine's own run id", "run-1", dao.rows[id]!!.runId)
    }

    @Test
    fun `a run that cannot start releases the claim`() = runBlocking {
        val id = add()
        val ok = delegation.delegate(id, member) { null }
        assertFalse(ok)
        assertEquals(
            "a failed dispatch must not park the task until its lease lapses",
            RoomTaskEntity.Status.OPEN.wire,
            dao.rows[id]!!.status,
        )
        assertNull(dao.rows[id]!!.runId)
    }

    @Test
    fun `a run that throws releases the claim`() = runBlocking {
        val id = add()
        val ok = delegation.delegate(id, member) { error("provider 500") }
        assertFalse(ok)
        assertEquals(RoomTaskEntity.Status.OPEN.wire, dao.rows[id]!!.status)
        assertNull(dao.rows[id]!!.ownerMember)
    }

    @Test
    fun `a stop while the run starts gives the claim back and goes on stopping`() = runBlocking {
        // B7 fix round: runCatching swallowed the cancellation, so a stopped start looked refused.
        val id = add()
        val stopped = runCatching { delegation.delegate(id, member) { throw kotlinx.coroutines.CancellationException("stopped") } }
        assertTrue("the stop was not swallowed: $stopped", stopped.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(RoomTaskEntity.Status.OPEN.wire, dao.rows[id]!!.status)
        assertNull(dao.rows[id]!!.runId)
    }

    @Test
    fun `a task somebody else already holds is not delegated at all`() = runBlocking {
        val id = add()
        store.claim(id, "member-b")
        var started = false
        val ok = delegation.delegate(id, member) { started = true; "run-1" }
        assertFalse(ok)
        assertFalse("no second run may start for a task already owned", started)
    }

    @Test
    fun `a finished run closes its task with the run's own text`() = runBlocking {
        val id = add()
        delegation.delegate(id, member) { "run-1" }
        val settled = delegation.reconcile { runId ->
            if (runId == "run-1") RoomDelegation.Outcome(true, "  the answer  ") else null
        }
        assertEquals(1, settled)
        assertEquals(RoomTaskEntity.Status.DONE.wire, dao.rows[id]!!.status)
        assertEquals("the answer", dao.rows[id]!!.result)
    }

    @Test
    fun `a failed run parks the task instead of passing it`() = runBlocking {
        val id = add()
        delegation.delegate(id, member) { "run-1" }
        delegation.reconcile { RoomDelegation.Outcome(false, "provider 500") }
        assertEquals(RoomTaskEntity.Status.BLOCKED.wire, dao.rows[id]!!.status)
        assertEquals("provider 500", dao.rows[id]!!.blockedOn)
    }

    @Test
    fun `a run that is still going is left alone`() = runBlocking {
        val id = add()
        delegation.delegate(id, member) { "run-1" }
        val settled = delegation.reconcile { null }
        assertEquals(0, settled)
        assertEquals(RoomTaskEntity.Status.CLAIMED.wire, dao.rows[id]!!.status)
    }

    @Test
    fun `a late answer cannot close a task whose lease lapsed`() = runBlocking {
        val id = add()
        delegation.delegate(id, member) { "run-1" }
        now += RoomTaskStore.LEASE_MS + 1
        // Reading the board expires the lease and drops the run link; a second worker then takes it.
        store.read(conversation)
        store.claim(id, "member-b")
        val settled = delegation.reconcile { RoomDelegation.Outcome(true, "stale answer") }
        assertEquals("the old run must not settle somebody else's task", 0, settled)
        assertEquals("member-b", dao.rows[id]!!.ownerMember)
        assertNull(dao.rows[id]!!.result)
    }

    @Test
    fun `work claimed without a run is visible as awaiting a worker`() = runBlocking {
        val id = add()
        store.claim(id, member)
        val awaiting = delegation.awaitingWorker(conversation)
        assertEquals(listOf(id), awaiting.map { it.id })
    }
}
