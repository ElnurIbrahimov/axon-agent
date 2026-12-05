package me.rerere.rikkahub.subagent

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Batch 4 Team: a background team of N wakes its parent ONCE, with N results in one message,
 * even when members finish at the same moment. Each member's completion arrives at an atomic
 * latch and exactly one arrival (the last) posts: never two posts, never none.
 */
class SubAgentTeamNotifyOnceTest {

    private fun run(id: String, status: SubAgentStatus) = SubAgentRun(
        id = id,
        parentChatId = "chat",
        parentAssistantId = "asst",
        label = "label-$id",
        task = "t",
        modelId = null,
        tools = null,
        runInBackground = true,
        timeoutSeconds = 300,
        maxTrips = 12,
        status = status,
        result = "result of $id",
        startedAtMs = 0L,
        finishedAtMs = 1_000L,
        teamId = "call-1",
    )

    @Test
    fun `three members finishing together post exactly one message with three parts`() {
        val pool = Executors.newFixedThreadPool(3)
        try {
            repeat(500) {
                val runs = listOf(run("a", SubAgentStatus.SUCCEEDED), run("b", SubAgentStatus.FAILED), run("c", SubAgentStatus.SUCCEEDED))
                val latch = TeamJoinLatch(size = runs.size)
                val posts = Collections.synchronizedList(mutableListOf<List<UIMessagePart.SubAgentResult>>())
                val start = CountDownLatch(1)
                val done = CountDownLatch(runs.size)
                runs.forEach { member ->
                    pool.execute {
                        start.await()
                        if (latch.arrive(member.status == SubAgentStatus.SUCCEEDED)) {
                            posts.add(SubAgentTeam.joinParts(runs, emptyMap(), emptyMap(), nowMs = 2_000L))
                        }
                        done.countDown()
                    }
                }
                start.countDown()
                assertTrue(done.await(5, TimeUnit.SECONDS))
                assertEquals("exactly one post per team", 1, posts.size)
                assertEquals(listOf("a", "b", "c"), posts.single().map { it.runId })
                assertTrue(latch.hasFired)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `nobody posts before the last member arrives`() {
        val latch = TeamJoinLatch(size = 3)
        assertFalse(latch.arrive(succeeded = true))
        assertFalse(latch.arrive(succeeded = true))
        assertTrue(latch.arrive(succeeded = false))
        assertFalse("a late arrival never posts again", latch.arrive(succeeded = true))
    }

    @Test
    fun `with wait any the first success posts, and only once`() {
        val latch = TeamJoinLatch(size = 3, firstWins = true)
        assertFalse("a failure is not the answer", latch.arrive(succeeded = false))
        assertTrue(latch.arrive(succeeded = true))
        assertFalse(latch.arrive(succeeded = true))
        val allFailed = TeamJoinLatch(size = 2, firstWins = true)
        assertFalse(allFailed.arrive(succeeded = false))
        assertTrue("with no success, the last one still posts", allFailed.arrive(succeeded = false))
    }

    @Test
    fun `each joined part keeps its requester and its team`() {
        val parts = SubAgentTeam.joinParts(
            listOf(run("a", SubAgentStatus.SUCCEEDED), run("b", SubAgentStatus.CANCELLED).copy(error = "stopped by you")),
            mapOf("a" to SubAgentEvidence(listOf("search_web"), searches = 1, sourcesRead = 0)),
            mapOf("a" to "Scout"),
            nowMs = 2_000L,
        )
        assertEquals(listOf("asst", "asst"), parts.map { it.requester })
        assertEquals("call-1", (parts[0].metadata!!["team"] as JsonPrimitive).content)
        assertEquals("Scout", (parts[0].metadata!!["agent"] as JsonPrimitive).content)
        assertEquals("CANCELLED", parts[1].status)
        assertEquals("stopped by you", parts[1].error)
    }

    @Test
    fun `a join's parts split one tool-output budget`() {
        assertEquals(32 * 1024, SubAgentTeam.joinPartBytes(1))
        assertEquals(32 * 1024 / 4, SubAgentTeam.joinPartBytes(4))
        val big = UIMessagePart.SubAgentResult("r", "l", "SUCCEEDED", result = "y".repeat(40_000))
        val capped = SubAgentTeam.withResultShare(big, SubAgentTeam.joinPartBytes(4))
        assertTrue(capped.result!!.length < 8_400)
        assertTrue(capped.result!!.contains("truncated"))
        val text = me.rerere.rikkahub.data.ai.subAgentResultModelText(capped)
        assertTrue("the label format holds", text.contains("[Sub-agent l — SUCCEEDED]"))
        assertTrue(text.contains("not a user message"))
    }
}
