package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.ai.ReflectionPolicy
import me.rerere.rikkahub.data.ai.TurnClock
import me.rerere.rikkahub.room.RoomMemberTurn
import me.rerere.rikkahub.room.RoomWake
import me.rerere.rikkahub.room.WakeReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Each retry of a turn starts from the attempt that failed and changes only what that retry
 * changes. A retry that rebuilt its arguments by hand forgot one: the failover dropped the
 * reflection retry's 12-step limit, so a stuck task got the full step limit again on the backup.
 */
class TurnAttemptTest {

    private val sam = Uuid.random()
    private val primary = Uuid.random()
    private val backup = Uuid.random()
    private val stoppedReply = Uuid.random()
    private val firstClock = TurnClock(deadlineMs = 1_000L)

    /** An attempt with every field set to something other than its default. */
    private val full = TurnAttempt(
        messageRange = 0..3,
        allowContextRetry = true,
        failoverChain = listOf(primary),
        failoverIndex = 1,
        reflectionDepth = 1,
        reflectionNote = "read the log first",
        maxStepsOverride = 12,
        modelOverrideId = Uuid.random(),
        turnDeadlineMs = 1_000L,
        turnClock = firstClock,
        speakerAssistantId = sam,
        roomWake = RoomWake(member = sam, isLast = false, reason = WakeReason.MENTIONED),
        continueReplyId = stoppedReply,
        continueMode = ContinueMode.TASK,
        resumeAttempt = 1,
        roomSealedIds = setOf(stoppedReply),
        roomTurn = RoomMemberTurn(
            member = sam,
            wake = RoomWake(member = sam, isLast = false, reason = WakeReason.MENTIONED),
            kind = RoomMemberTurn.Kind.WAVE,
            anchorId = null,
            write = { },
        ),
    )

    private val chain = listOf(primary, backup)
    private val clock = TurnClock(deadlineMs = 2_000L)
    private val sealed = setOf(stoppedReply, Uuid.random())

    @Test
    fun `a first entry is a plain turn that may compact once`() {
        val fresh = TurnAttempt()
        assertTrue(fresh.allowContextRetry)
        assertNull(fresh.messageRange)
        assertNull(fresh.maxStepsOverride)
        assertEquals(0, fresh.failoverIndex)
        assertEquals(0, fresh.reflectionDepth)
        assertEquals(0, fresh.resumeAttempt)
        assertEquals(ContinueMode.TEXT, fresh.continueMode)
    }

    @Test
    fun `every retry starts from the turn's resolved state and never compacts twice`() {
        val base = full.forRetries(chain, turnDeadlineMs = 2_000L, turnClock = clock, roomSealedIds = sealed)

        assertFalse("a retry never compacts for a too-long request again", base.allowContextRetry)
        assertEquals(
            "only the chain, deadline, clock and sealed ids are the resolved ones; the rest rides along",
            full.copy(
                allowContextRetry = false,
                failoverChain = chain,
                turnDeadlineMs = 2_000L,
                turnClock = clock,
                roomSealedIds = sealed,
            ),
            base,
        )
    }

    @Test
    fun `a regenerate whose new version is written retries as an ordinary turn`() {
        val retry = full.withoutRange()

        assertNull(retry.messageRange)
        assertEquals(full.copy(messageRange = null), retry)
    }

    @Test
    fun `a failover keeps the step limit, the member, the wake and the range`() {
        val retry = full.forRetries(chain, 2_000L, clock, sealed).onFallback(nextIndex = 2)

        assertEquals("the reflection retry's short limit survives the failover", 12, retry.maxStepsOverride)
        assertEquals(sam, retry.speakerAssistantId)
        assertEquals(full.roomWake, retry.roomWake)
        assertSame("the member's place among others writing at once", full.roomTurn, retry.roomTurn)
        assertEquals(0..3, retry.messageRange)
        assertEquals(
            "a failover moves one link on and carries on as a normal turn, not a Continue",
            full.copy(
                allowContextRetry = false,
                failoverChain = chain,
                failoverIndex = 2,
                turnDeadlineMs = 2_000L,
                turnClock = clock,
                roomSealedIds = sealed,
                continueReplyId = null,
                continueMode = ContinueMode.TEXT,
            ),
            retry,
        )
    }

    @Test
    fun `the reflection retry runs once more with its note on a short step limit`() {
        val first = full.copy(reflectionDepth = 0, reflectionNote = null, maxStepsOverride = null)

        val retry = first.afterReflection("try the other folder")

        assertEquals(
            first.copy(
                reflectionDepth = 1,
                reflectionNote = "try the other folder",
                maxStepsOverride = ReflectionPolicy.REFLECTION_MAX_EXTRA_STEPS,
                continueReplyId = null,
                continueMode = ContinueMode.TEXT,
            ),
            retry,
        )
    }

    @Test
    fun `a reflection retry that fails over still has its 12 steps`() {
        val reflected = full.copy(reflectionDepth = 0, maxStepsOverride = null)
            .forRetries(listOf(primary, backup), 1_000L, firstClock, null)
            .afterReflection("answer from what you have")
        val onBackup = reflected.forRetries(reflected.failoverChain, 1_000L, firstClock, null).onFallback(nextIndex = 2)

        assertEquals(12, onBackup.maxStepsOverride)
        assertEquals("it does not reflect a second time", 1, onBackup.reflectionDepth)
        assertEquals("answer from what you have", onBackup.reflectionNote)
    }

    @Test
    fun `a resume after a dropped connection continues the reply's text and counts one more`() {
        val resumed = full.resumeReply(stoppedReply)

        assertEquals(
            full.copy(
                messageRange = null,
                continueReplyId = stoppedReply,
                continueMode = ContinueMode.TEXT,
                resumeAttempt = 2,
            ),
            resumed,
        )
    }

    @Test
    fun `asking again after a cut call keeps the turn as it is and counts one more`() {
        assertEquals(full.copy(messageRange = null, resumeAttempt = 2), full.afterCutCall())
    }

    @Test
    fun `an auto-continue takes a fresh budget and leaves the room's wake behind`() {
        val half = Uuid.random()

        val continued = full.autoContinue(half, ContinueMode.TASK, turnDeadlineMs = 5_000L)

        assertEquals(
            full.copy(
                messageRange = null,
                turnDeadlineMs = 5_000L,
                turnClock = null,
                roomWake = null,
                roomSealedIds = null,
                continueReplyId = half,
                continueMode = ContinueMode.TASK,
                resumeAttempt = 2,
            ),
            continued,
        )
        assertEquals("the member still finishes its own reply", sam, continued.speakerAssistantId)
        assertEquals(12, continued.maxStepsOverride)
        assertNull("no long task: the re-entry starts a new budget", full.autoContinue(half, ContinueMode.TEXT, null).turnDeadlineMs)
    }
}
