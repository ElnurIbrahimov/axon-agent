package me.rerere.rikkahub.subagent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A team leaves one child chat per member. Finished ones older than 14 days are pruned; pinned,
 * locked and still-running ones stay, and the owner's own chats are never touched.
 */
class SubAgentChildRetentionTest {

    private val day = 24L * 60 * 60 * 1000
    private val now = 1_800_000_000_000L

    private fun child(id: String, ageDays: Long, title: String = "[Sub-agent] $id", pinned: Boolean = false, locked: Boolean = false, isRoom: Boolean = false) =
        ChildChatRow(id = id, title = title, pinned = pinned, updatedAtMs = now - ageDays * day, locked = locked, isRoom = isRoom)

    private fun subRun(id: String, child: String?, status: SubAgentStatus) = SubAgentRun(
        id = id, parentChatId = "parent", parentAssistantId = "assistant", label = id, task = "t",
        modelId = null, tools = null, runInBackground = false, timeoutSeconds = 60, maxTrips = 4,
        status = status, startedAtMs = now - 20 * day, childConversationId = child,
    )

    private fun select(chats: List<ChildChatRow>, registered: Set<String> = emptySet(), active: Set<String> = emptySet()) =
        selectExpiredChildChats(chats, registered, active, now)

    @Test
    fun `a finished child chat goes after 14 days, not before`() {
        val chats = listOf(child("old", 15), child("edge", 14), child("fresh", 13))

        assertEquals(listOf("old", "edge"), select(chats))
    }

    @Test
    fun `pinned, locked and room chats are kept however old`() {
        val chats = listOf(
            child("pinned", 40, pinned = true),
            child("locked", 40, locked = true),
            child("room", 40, isRoom = true),
            child("plain", 40),
        )

        assertEquals(listOf("plain"), select(chats))
    }

    @Test
    fun `the owner's own chats are never candidates`() {
        val chats = listOf(child("mine", 90, title = "Trip plan"), child("scheduled", 90, title = "[Scheduled] Brief"))

        assertTrue(select(chats).isEmpty())
    }

    @Test
    fun `a renamed chat the registry knows as a run's child is a candidate`() {
        val chats = listOf(child("renamed", 30, title = "Notes"), child("stranger", 30, title = "Notes"))

        assertEquals(listOf("renamed"), select(chats, registered = setOf("renamed")))
    }

    @Test
    fun `chats of runs still going are kept`() {
        val runs = listOf(
            subRun("r1", child = "running", status = SubAgentStatus.RUNNING),
            subRun("r2", child = "pending", status = SubAgentStatus.PENDING),
            subRun("r3", child = "done", status = SubAgentStatus.SUCCEEDED),
            subRun("r4", child = "failed", status = SubAgentStatus.FAILED),
            subRun("r5", child = null, status = SubAgentStatus.RUNNING),
        )
        val active = activeChildChatIds(runs, generatingIds = setOf("generating"), headlessIds = setOf("headless"))
        val chats = listOf("running", "pending", "done", "failed", "generating", "headless").map { child(it, 30) }

        assertEquals(setOf("running", "pending", "generating", "headless"), active)
        assertEquals(listOf("done", "failed"), select(chats, active = active))
    }

    @Test
    fun `the sweep deletes the selection, keeps going past a failure and reports it`() = runBlocking {
        val chats = listOf(child("a", 20), child("boom", 20), child("changed", 20), child("b", 20), child("fresh", 1))
        val asked = mutableListOf<String>()

        val result = sweepExpiredChildChats(chats, emptySet(), emptySet(), now) { id ->
            asked += id
            when (id) {
                "boom" -> throw IllegalStateException("disk full")
                "changed" -> false // pinned or started since the selection
                else -> true
            }
        }

        assertEquals(listOf("a", "boom", "changed", "b"), asked)
        assertEquals(listOf("a", "b"), result.deleted)
        assertEquals(listOf("changed"), result.skipped)
        assertEquals(listOf("boom"), result.failed.map { it.first })
    }

    @Test
    fun `cancelling the worker stops the sweep instead of being counted as a failure`() {
        try {
            runBlocking {
                sweepExpiredChildChats(listOf(child("a", 20), child("b", 20)), emptySet(), emptySet(), now) {
                    throw CancellationException("worker stopped")
                }
            }
            fail("cancellation must propagate")
        } catch (e: CancellationException) {
            assertEquals("worker stopped", e.message)
        }
    }
}
