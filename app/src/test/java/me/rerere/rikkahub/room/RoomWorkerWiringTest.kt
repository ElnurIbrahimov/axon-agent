package me.rerere.rikkahub.room

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.entity.RoomTaskEntity
import me.rerere.rikkahub.subagent.SubAgentEngine
import me.rerere.rikkahub.subagent.SubAgentRequest
import me.rerere.rikkahub.subagent.SubAgentRun
import me.rerere.rikkahub.subagent.SubAgentStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit/2026-10-29 room-5 - the wiring between a board row and a real worker run.
 *
 * The engine is a lambda here, which is the point: the two behaviours that matter - which run id the
 * claim adopts, and what a terminal status writes back - can be asserted without a provider, a
 * network or five minutes of waiting.
 */
class RoomWorkerWiringTest {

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

    private fun wiring(
        dispatch: suspend (String, SubAgentRequest) -> SubAgentEngine.DispatchResult,
    ) = RoomWorkerWiring(
        store = store,
        lookupRun = { id -> runs[id] },
        dispatch = dispatch,
    )

    private fun add(): String = runBlocking { store.add(conversation, "research the vendors")!! }

    @Test
    fun `a background worker is dispatched and its run id becomes the claim`() = runBlocking {
        val id = add()
        store.claim(id, member)
        var seen: SubAgentRequest? = null
        val ok = wiring { _, request ->
            seen = request
            SubAgentEngine.DispatchResult.Ok(run("run-7", SubAgentStatus.PENDING))
        }.delegate(conversation, member, id, "research the vendors", "compare three")
        assertTrue(ok)
        assertEquals("run-7", dao.rows[id]!!.runId)
        assertTrue("the worker must be background, never blocking the round", seen!!.runInBackground)
        assertTrue(seen!!.task.contains("research the vendors"))
        assertTrue("the detail must travel with the task", seen!!.task.contains("compare three"))
    }

    @Test
    fun `a rejected dispatch leaves the task claimable again`() = runBlocking {
        val id = add()
        val ok = wiring { _, _ ->
            SubAgentEngine.DispatchResult.Reject("no_recursion", "inside a headless run")
        }.delegate(conversation, member, id, "x", null)
        assertFalse(ok)
        assertEquals(RoomTaskEntity.Status.OPEN.wire, dao.rows[id]!!.status)
        assertNull(dao.rows[id]!!.runId)
    }

    @Test
    fun `a task somebody else holds is not dispatched`() = runBlocking {
        val id = add()
        store.claim(id, "member-b")
        var dispatched = false
        val ok = wiring { _, _ ->
            dispatched = true
            SubAgentEngine.DispatchResult.Ok(run("run-1", SubAgentStatus.PENDING))
        }.delegate(conversation, member, id, "x", null)
        assertFalse(ok)
        assertFalse(dispatched)
    }

    @Test
    fun `a succeeded run closes the task with its text`() = runBlocking {
        val id = add()
        store.claimForRun(id, member, "run-1")
        runs["run-1"] = run("run-1", SubAgentStatus.SUCCEEDED, result = "  three vendors  ")
        assertEquals(1, wiring { _, _ -> error("must not dispatch") }.reconcile())
        assertEquals(RoomTaskEntity.Status.DONE.wire, dao.rows[id]!!.status)
        assertEquals("three vendors", dao.rows[id]!!.result)
    }

    @Test
    fun `a running worker is left alone`() = runBlocking {
        val id = add()
        store.claimForRun(id, member, "run-1")
        runs["run-1"] = run("run-1", SubAgentStatus.RUNNING)
        assertEquals(0, wiring { _, _ -> error("must not dispatch") }.reconcile())
        assertEquals(RoomTaskEntity.Status.CLAIMED.wire, dao.rows[id]!!.status)
    }

    @Test
    fun `a timed out worker parks the task with the reason`() = runBlocking {
        val id = add()
        store.claimForRun(id, member, "run-1")
        runs["run-1"] = run("run-1", SubAgentStatus.TIMED_OUT)
        assertEquals(1, wiring { _, _ -> error("must not dispatch") }.reconcile())
        assertEquals(RoomTaskEntity.Status.BLOCKED.wire, dao.rows[id]!!.status)
        assertNotNull(dao.rows[id]!!.blockedOn)
        assertTrue(dao.rows[id]!!.blockedOn!!.isNotBlank())
    }

    @Test
    fun `an unknown run id leaves its task claimed`() = runBlocking {
        val id = add()
        store.claimForRun(id, member, "gone")
        // A registry that lost its memory (process death) must not settle anything.
        assertEquals(0, wiring { _, _ -> error("must not dispatch") }.reconcile())
        assertEquals(RoomTaskEntity.Status.CLAIMED.wire, dao.rows[id]!!.status)
    }
}
