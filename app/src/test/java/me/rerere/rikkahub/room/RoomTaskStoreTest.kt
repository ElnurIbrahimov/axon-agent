package me.rerere.rikkahub.room

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit/2026-10-29 room-3 - the board's rules.
 *
 * The fake below is not a stub that returns canned values: it reproduces the DAO's CONDITIONAL
 * UPDATE semantics (status guards, `owner_member = :member`, lease expiry), because those clauses
 * are where the concurrency safety actually lives. A fake that always returned 1 would let the
 * store's rules pass while the real SQL let two members claim the same task.
 */
class RoomTaskStoreTest {

    private val conversation = "conv-1"

    private var now = 1_000_000L
    private val dao = RoomTaskFakeDao()
    private val store = RoomTaskStore(dao = dao, nowMs = { now }, newId = { "task-${dao.rows.size + 1}" })

    @Test
    fun `a blank title is not recorded`() = runBlocking {
        assertNull(store.add(conversation, "   "))
        assertEquals(0, store.read(conversation).size)
    }

    @Test
    fun `a long title is truncated, not rejected`() = runBlocking {
        val id = store.add(conversation, "x".repeat(500))
        assertNotNull(id)
        assertEquals(RoomTaskStore.TITLE_MAX, dao.rows[id]!!.title.length)
    }

    @Test
    fun `a task starts unowned and open`() = runBlocking {
        val id = store.add(conversation, "check the migrations")!!
        val task = store.read(conversation).single()
        assertEquals(RoomTaskEntity.Status.OPEN.wire, task.status)
        assertNull(task.ownerMember)
        assertEquals(0, task.attempts)
        assertEquals(id, task.id)
    }

    @Test
    fun `only one member can claim the same task`() = runBlocking {
        val id = store.add(conversation, "write the parser")!!
        assertTrue(store.claim(id, "member-a"))
        assertFalse("a second claim must lose", store.claim(id, "member-b"))
        assertEquals("member-a", store.read(conversation).single().ownerMember)
    }

    @Test
    fun `a claim records an attempt and a lease`() = runBlocking {
        val id = store.add(conversation, "draft the reply")!!
        store.claim(id, "member-a")
        val task = dao.rows[id]!!
        assertEquals(1, task.attempts)
        assertEquals(now + RoomTaskStore.LEASE_MS, task.leaseUntilMs)
    }

    @Test
    fun `an expired lease returns the task to the pool`() = runBlocking {
        val id = store.add(conversation, "long job")!!
        store.claim(id, "member-a")
        now += RoomTaskStore.LEASE_MS + 1
        val task = store.read(conversation).single()
        assertEquals("an abandoned claim must not be permanent", RoomTaskEntity.Status.OPEN.wire, task.status)
        assertNull(task.ownerMember)
        assertTrue("the attempt is still on the record", task.attempts == 1)
    }

    @Test
    fun `only the owner can complete or block its task`() = runBlocking {
        val id = store.add(conversation, "ship it")!!
        store.claim(id, "member-a")
        assertFalse("a non-owner cannot close it", store.complete(id, "member-b", "done"))
        assertFalse("a non-owner cannot park it", store.block(id, "member-b", "need access"))
        assertTrue(store.complete(id, "member-a", "shipped"))
        assertEquals(RoomTaskEntity.Status.DONE.wire, dao.rows[id]!!.status)
        assertEquals("shipped", dao.rows[id]!!.result)
    }

    @Test
    fun `a blocked task keeps the reason and can be re-claimed`() = runBlocking {
        val id = store.add(conversation, "deploy")!!
        store.claim(id, "member-a")
        assertTrue(store.block(id, "member-a", "needs a token"))
        assertEquals("needs a token", dao.rows[id]!!.blockedOn)
        assertTrue("the same owner may pick it back up", store.claim(id, "member-a"))
    }

    @Test
    fun `a done task cannot be claimed or blocked again`() = runBlocking {
        val id = store.add(conversation, "one way")!!
        store.claim(id, "member-a")
        store.complete(id, "member-a", "done")
        assertFalse(store.claim(id, "member-b"))
        assertFalse(store.block(id, "member-a", "changed my mind"))
    }

    @Test
    fun `a settled run marks the task done and adopts the result`() = runBlocking {
        val id = store.add(conversation, "research it")!!
        store.claim(id, "member-a")
        assertTrue(store.attachRun(id, "run-1"))
        assertTrue(store.settleRun(id, "run-1", ok = true, text = "  the answer  "))
        assertEquals(RoomTaskEntity.Status.DONE.wire, dao.rows[id]!!.status)
        assertEquals("the answer", dao.rows[id]!!.result)
    }

    @Test
    fun `a failed run blocks the task instead of passing it`() = runBlocking {
        val id = store.add(conversation, "research it")!!
        store.claim(id, "member-a")
        store.attachRun(id, "run-1")
        assertTrue(store.settleRun(id, "run-1", ok = false, text = "provider 500"))
        val task = dao.rows[id]!!
        assertEquals(RoomTaskEntity.Status.BLOCKED.wire, task.status)
        assertEquals("provider 500", task.blockedOn)
        assertNull("a failure is not a result", task.result)
    }

    @Test
    fun `claiming for a run attaches the run in the same step`() = runBlocking {
        val id = store.add(conversation, "delegate me")!!
        assertTrue(store.claimForRun(id, "member-a", "run-1"))
        val task = dao.rows[id]!!
        assertEquals(RoomTaskEntity.Status.CLAIMED.wire, task.status)
        assertEquals("run-1", task.runId)
        assertEquals(1, task.attempts)
        assertEquals(now + RoomTaskStore.LEASE_MS, task.leaseUntilMs)
    }

    @Test
    fun `a delegated task cannot be claimed by a second worker`() = runBlocking {
        val id = store.add(conversation, "one worker only")!!
        assertTrue(store.claimForRun(id, "member-a", "run-1"))
        assertFalse("a run already owns this task", store.claimForRun(id, "member-b", "run-2"))
        assertEquals("run-1", dao.rows[id]!!.runId)
    }

    @Test
    fun `an expired lease drops the run link so a late answer cannot land`() = runBlocking {
        val id = store.add(conversation, "slow worker")!!
        store.claimForRun(id, "member-a", "run-1")
        now += RoomTaskStore.LEASE_MS + 1
        // Reading the board is what expires leases; after that the run is presumed dead.
        val task = store.read(conversation).single()
        assertNull("the run link must not outlive the lease", task.runId)
        assertEquals(RoomTaskEntity.Status.OPEN.wire, task.status)
        assertFalse(
            "a worker that wakes up late must not close a task it no longer owns",
            store.settleRun(id, "run-1", ok = true, text = "late"),
        )
    }

    @Test
    fun `a run id can be settled only by its own task`() = runBlocking {
        val first = store.add(conversation, "one")!!
        val second = store.add(conversation, "two")!!
        store.claim(first, "member-a")
        store.claim(second, "member-b")
        store.attachRun(first, "run-a")
        store.attachRun(second, "run-b")
        assertFalse("the run id is the idempotency key", store.settleRun(first, "run-b", ok = true, text = "x"))
        assertTrue(store.settleRun(first, "run-a", ok = true, text = "y"))
    }

    @Test
    fun `the board lists live work before finished work`() = runBlocking {
        val first = store.add(conversation, "first")!!
        store.add(conversation, "second")
        store.claim(first, "member-a")
        store.complete(first, "member-a", "done")
        val board = store.read(conversation)
        assertEquals("second", board.first().title)
        assertEquals("first", board.last().title)
    }
}
