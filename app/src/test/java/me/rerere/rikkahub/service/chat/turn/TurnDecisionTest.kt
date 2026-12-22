package me.rerere.rikkahub.service.chat.turn

import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.ai.ReflectionPolicy
import me.rerere.rikkahub.data.ai.isContextLimitError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * What a turn does after its stream ended ([decideNext]), row by row. That the runner gathers these
 * facts from a real turn, and carries the choice out, is the Turn*ScenarioTest classes' and
 * TurnTranscriptTest's.
 */
class TurnDecisionTest {

    private val reply = Uuid.random()

    /** A turn that finished by itself. */
    private val finished = TurnFacts(
        failed = false,
        cancelled = false,
        roomMember = false,
        contextLimit = false,
        mayShrink = false,
        tailAllowsFailover = false,
        failoverReason = null,
        nextFallback = null,
        mayReflect = false,
    )

    /** A turn that failed with no way out. */
    private val failed = finished.copy(failed = true)

    /** A turn the provider refused as too long, with every way out open. */
    private val refused = failed.copy(
        contextLimit = true,
        mayShrink = true,
        tailAllowsFailover = true,
        failoverReason = "context limit",
        nextFallback = 1,
    )

    private val guidance = ReflectionPolicy.Outcome.Guidance("read the file first")

    @Test
    fun `each line of the choice`() {
        val rows = listOf(
            Triple("too long: a summary comes before another model", refused, TurnNext.ShrinkAndRetry),
            Triple("no summary possible: the next model", refused.copy(mayShrink = false), TurnNext.SwitchModel(1, "context limit")),
            Triple("not too long: the next model", refused.copy(contextLimit = false), TurnNext.SwitchModel(1, "context limit")),
            Triple("a half-written answer stays with its model", refused.copy(mayShrink = false, tailAllowsFailover = false), TurnNext.Settle),
            Triple("a failure no other model would mend", refused.copy(mayShrink = false, failoverReason = null), TurnNext.Settle),
            Triple("the chain is used up", refused.copy(mayShrink = false, nextFallback = null), TurnNext.Settle),
            Triple("the app stopped the turn", finished.copy(mayReflect = true), TurnNext.Reflect),
            Triple("the look found a way", finished.copy(mayReflect = true, reflection = guidance), TurnNext.RetryWithGuidance("read the file first")),
            Triple("the look gave up", finished.copy(mayReflect = true, reflection = ReflectionPolicy.Outcome.GiveUp("no")), TurnNext.Settle),
            Triple("the look said nothing", finished.copy(mayReflect = true, reflection = ReflectionPolicy.Outcome.None), TurnNext.Settle),
            Triple("a dropped reply is picked up", failed.copy(settled = true, resumeId = reply), TurnNext.ResumeReply(reply)),
            Triple("nothing to pick up", failed.copy(settled = true), TurnNext.Fail),
            Triple("finished: the status clears first", finished, TurnNext.Settle),
            Triple("finished", finished.copy(settled = true), TurnNext.Finish),
        )
        for ((what, facts, next) in rows) assertEquals(what, next, decideNext(facts))
    }

    @Test
    fun `a cancelled turn never retries`() {
        // Every way out is open but the summary: a Stop's failure names no context limit.
        assertFalse(CancellationException("StandaloneCoroutine was cancelled").isContextLimitError())
        val stopped = refused.copy(cancelled = true, contextLimit = false, mayReflect = true, resumeId = reply)
        assertEquals(TurnNext.Settle, decideNext(stopped))
        assertEquals(TurnNext.Fail, decideNext(stopped.copy(settled = true)))
        // The summary's row alone does not ask about a Stop, and the turn never did: what keeps a
        // Stop out of it is only that no Stop names a context limit.
        assertEquals(TurnNext.ShrinkAndRetry, decideNext(refused.copy(cancelled = true)))
    }

    @Test
    fun `a room member never shrinks, reflects or resumes`() {
        // It may still move on to its next model.
        val member = refused.copy(roomMember = true)
        assertEquals(TurnNext.SwitchModel(1, "context limit"), decideNext(member))
        val lastModel = member.copy(nextFallback = null)
        assertEquals(TurnNext.Settle, decideNext(lastModel))
        assertEquals(TurnNext.Fail, decideNext(lastModel.copy(settled = true, resumeId = reply)))
        val stoppedByTheApp = finished.copy(roomMember = true, mayReflect = true)
        assertEquals(TurnNext.Settle, decideNext(stoppedByTheApp))
        assertEquals(TurnNext.Settle, decideNext(stoppedByTheApp.copy(reflection = guidance)))
        assertEquals(TurnNext.Finish, decideNext(stoppedByTheApp.copy(settled = true)))
    }

    @Test
    fun `a failed shrink still allows a model switch, and is not tried again`() {
        val noSummary = refused.copy(shrinkFailed = true)
        assertEquals(TurnNext.SwitchModel(1, "context limit"), decideNext(noSummary))
        assertEquals(TurnNext.Settle, decideNext(noSummary.copy(nextFallback = null)))
    }

    @Test
    fun `guidance is asked for once`() {
        val stoppedByTheApp = finished.copy(mayReflect = true)
        assertEquals(TurnNext.Reflect, decideNext(stoppedByTheApp))
        for (outcome in listOf(ReflectionPolicy.Outcome.None, ReflectionPolicy.Outcome.GiveUp("no"))) {
            val looked = stoppedByTheApp.copy(reflection = outcome)
            assertEquals(TurnNext.Settle, decideNext(looked))
            assertEquals(TurnNext.Finish, decideNext(looked.copy(settled = true)))
        }
    }

    @Test
    fun `the reply to pick up is only asked about once the retries are turned down`() {
        // Known too early (it never is), it would still wait for the summary and the next model.
        assertEquals(TurnNext.ShrinkAndRetry, decideNext(refused.copy(resumeId = reply)))
        assertEquals(TurnNext.SwitchModel(1, "context limit"), decideNext(refused.copy(shrinkFailed = true, resumeId = reply)))
        assertEquals(TurnNext.Settle, decideNext(failed.copy(resumeId = reply)))
    }
}
