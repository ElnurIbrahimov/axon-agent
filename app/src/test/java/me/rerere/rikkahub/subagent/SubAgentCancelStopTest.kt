package me.rerere.rikkahub.subagent

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Full-protocol round - the cancellation twin of [SubAgentTimeoutStopTest]: a cancelled (or
 * failed) run must also stop the CHILD conversation's generation. Tearing down only the
 * supervisor coroutine left the child generating up to its turn budget, and the finally
 * unmark flipped its approval-gated calls to interactive Pending - wedged invisibly.
 * [stopChildGenerationOnCancel] is the extracted side effect, pinned here the same way
 * [finishSubAgentWait] is.
 */
class SubAgentCancelStopTest {

    private fun run(status: SubAgentStatus, background: Boolean = true, teamId: String? = null) = SubAgentRun(
        id = "r-$status",
        parentChatId = "chat",
        parentAssistantId = "asst",
        label = "label",
        task = "t",
        modelId = null,
        tools = null,
        runInBackground = background,
        timeoutSeconds = 300,
        maxTrips = 12,
        status = status,
        result = "partial",
        startedAtMs = 0L,
        teamId = teamId,
    )

    @Test
    fun `a stopped background run tells its chat nothing`() {
        assertFalse("Stop cancelled it: posting would start a new turn about it", shouldNotifyParent(run(SubAgentStatus.CANCELLED)))
        assertTrue(shouldNotifyParent(run(SubAgentStatus.SUCCEEDED)))
        assertTrue("a failure is news he should hear", shouldNotifyParent(run(SubAgentStatus.FAILED)))
        assertTrue(shouldNotifyParent(run(SubAgentStatus.TIMED_OUT)))
        assertFalse("a foreground run answers its own tool call", shouldNotifyParent(run(SubAgentStatus.SUCCEEDED, background = false)))
        assertFalse("a team posts once, from its join", shouldNotifyParent(run(SubAgentStatus.SUCCEEDED, teamId = "t1")))
        // A team: nothing when Stop cancelled every member; one result still posts the join.
        assertFalse(shouldPostTeamJoin(listOf(run(SubAgentStatus.CANCELLED, teamId = "t1"), run(SubAgentStatus.CANCELLED, teamId = "t1"))))
        assertTrue(shouldPostTeamJoin(listOf(run(SubAgentStatus.SUCCEEDED, teamId = "t1"), run(SubAgentStatus.CANCELLED, teamId = "t1"))))
    }

    @Test
    fun `cancel path stops the child generation`() = runBlocking {
        var stopped = false
        stopChildGenerationOnCancel { stopped = true }
        assertTrue("a cancelled run must stop the child generation", stopped)
    }

    @Test
    fun `stop still runs from an already-cancelled coroutine`() = runBlocking {
        // The production call sits inside the catch of a cancelled coroutine: the stop must
        // run under NonCancellable or it is skipped exactly when it is needed.
        var stopped = false
        val job = launch {
            try {
                awaitCancellation()
            } finally {
                stopChildGenerationOnCancel { stopped = true }
            }
        }
        // Let the child actually reach its suspension point: a coroutine cancelled before
        // its first dispatch never runs its body (or its finally) at all.
        yield()
        job.cancelAndJoin()
        assertTrue("stop must run under NonCancellable from a cancelled coroutine", stopped)
    }
}
