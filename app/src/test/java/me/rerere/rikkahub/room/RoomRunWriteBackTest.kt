package me.rerere.rikkahub.room

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.subagent.SubAgentStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B7 (converted from RoomWorkerWiringTest, whose class is gone): what a worker run writes back
 * onto its board row. The round controller and the crew-task driver both run
 * `RoomDelegation(store).reconcile { RoomDelegation.outcomeOf(registry.get(it)) }`; this is that
 * rule, plus the lease a helper's claim needs to outlast its run.
 */
class RoomRunWriteBackTest {

    private val conversation = "conv-1"
    private val member = "member-a"
    private var now = 1_000_000L
    private val dao = RoomTaskFakeDao()
    private val store = RoomTaskStore(dao = dao, nowMs = { now }, newId = { "task-${dao.rows.size + 1}" })
    private val runs = mutableMapOf<String, SubAgentRun>()

    private fun run(id: String, status: SubAgentStatus, result: String? = null, error: String? = null) =
        SubAgentRun(
            id = id,
            parentChatId = conversation,
            parentAssistantId = member,
            label = "label",
            task = "task",
            modelId = null,
            tools = null,
            runInBackground = true,
            timeoutSeconds = 300,
            maxTrips = 6,
            status = status,
            result = result,
            error = error,
            startedAtMs = now,
        )

    private suspend fun reconcile(): Int = RoomDelegation(store).reconcile { id -> RoomDelegation.outcomeOf(runs[id]) }

    private fun add(): String = runBlocking { store.add(conversation, "research the vendors")!! }

    @Test
    fun `a succeeded run closes the task with its text`() = runBlocking {
        val id = add()
        store.claimForRun(id, member, "run-1")
        runs["run-1"] = run("run-1", SubAgentStatus.SUCCEEDED, result = "  three vendors  ")
        assertEquals(1, reconcile())
        assertEquals(RoomTaskEntity.Status.DONE.wire, dao.rows[id]!!.status)
        assertEquals("three vendors", dao.rows[id]!!.result)
    }

    @Test
    fun `a pending or running worker is left alone`() = runBlocking {
        val id = add()
        store.claimForRun(id, member, "run-1")
        runs["run-1"] = run("run-1", SubAgentStatus.RUNNING)
        assertEquals(0, reconcile())
        runs["run-1"] = run("run-1", SubAgentStatus.PENDING)
        assertEquals(0, reconcile())
        assertEquals(RoomTaskEntity.Status.CLAIMED.wire, dao.rows[id]!!.status)
    }

    @Test
    fun `a timed out, failed or cancelled worker parks the task with the reason`() = runBlocking {
        for ((status, error) in listOf(SubAgentStatus.TIMED_OUT to null, SubAgentStatus.FAILED to "no model", SubAgentStatus.CANCELLED to null)) {
            val id = add()
            val runId = "run-$status"
            store.claimForRun(id, member, runId)
            runs[runId] = run(runId, status, error = error)
            assertTrue(reconcile() >= 1)
            assertEquals("$status", RoomTaskEntity.Status.BLOCKED.wire, dao.rows[id]!!.status)
            assertEquals(error ?: status.name.lowercase(), dao.rows[id]!!.blockedOn)
        }
    }

    @Test
    fun `an unknown run id leaves its task claimed`() = runBlocking {
        val id = add()
        store.claimForRun(id, member, "gone")
        // A registry that lost its memory (process death) must not settle anything.
        assertNull(RoomDelegation.outcomeOf(null))
        assertEquals(0, reconcile())
        assertEquals(RoomTaskEntity.Status.CLAIMED.wire, dao.rows[id]!!.status)
    }

    @Test
    fun `a helper's claim outlasts the board's ten minutes, so its result still settles the row`() = runBlocking {
        val id = add()
        // A 30-minute helper (B7 §5.1): the default lease would drop the run id at 10 minutes.
        assertTrue(RoomDelegation(store, newRunId = { "run-long" }).delegate(id, member, leaseMs = 32 * 60_000L) { it })
        now += 25 * 60_000L
        runs["run-long"] = run("run-long", SubAgentStatus.SUCCEEDED, result = "done late")
        assertEquals("still the run's after 25 minutes", "run-long", store.read(conversation).single().runId)
        assertEquals(1, reconcile())
        assertEquals(RoomTaskEntity.Status.DONE.wire, dao.rows[id]!!.status)
        assertNotNull(dao.rows[id]!!.result)
    }

    @Test
    fun `work he already holds, handed to a long helper, keeps the run past the claim's own lease`() = runBlocking {
        // B7 fix round: attaching a run to his own claim left its 10-minute lease, so the row
        // re-opened mid-run, the result was refused and a second run could start.
        val id = add()
        store.claim(id, member)
        assertTrue(RoomDelegation(store, newRunId = { "run-own" }).delegate(id, member, leaseMs = 32 * 60_000L) { it })
        now += 25 * 60_000L
        assertEquals("run-own", store.read(conversation).single().runId)
    }

    @Test
    fun `a run attaches only to the holder's own claim that has none yet`() = runBlocking {
        val id = add()
        assertFalse("an open task has no claim to attach to", store.attachRunToOwnClaim(id, member, "run-1"))
        assertFalse(store.attachRun(id, "run-1"))
        store.claim(id, "member-b")
        assertFalse("somebody else's claim", store.attachRunToOwnClaim(id, member, "run-1"))
        val mine = add()
        store.claim(mine, member)
        assertTrue(store.attachRunToOwnClaim(mine, member, "run-1", leaseMs = 32 * 60_000L))
        assertFalse("it already has a run", store.attachRunToOwnClaim(mine, member, "run-2"))
        assertEquals(now + 32 * 60_000L, dao.rows[mine]!!.leaseUntilMs)
    }
}
