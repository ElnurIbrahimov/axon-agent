package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pin for a chat-session edge the message-level unit harnesses cannot reach: the Stop path's
 * join must itself be non-cancellable so the pending-tool repair always runs even when the
 * caller's scope dies right after Stop.
 *
 * What each retry of a turn carries (range, failover, reflection and resume state, the one-shot
 * overrides) is a behaviour test now: TurnAttemptTest, ReentryCountersScenarioTest and
 * RegenerateContextRetryScenarioTest.
 */
class ChatLifecycleGuardTest {

    private fun chatServiceSource(): String =
        File("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")

    @Test
    fun `the stop join is bounded and non-cancellable so the repair always runs`() {
        // joinThenRepair's NonCancellable join, its 5 s bound and the deferred repair are
        // behaviour-tested in StopJoinTest; this pins that stopGeneration goes through it.
        val body = chatServiceSource()
            .substringAfter("suspend fun stopGeneration(")
            .substringBefore("\n    }\n")
        assertTrue(
            "Stop's join must be the bounded, non-cancellable one",
            body.contains("joinThenRepair(jobs, STOP_JOIN_TIMEOUT_MS, appScope) {"),
        )
        assertTrue(
            "the pending-tool repair is what runs after the join",
            body.contains("approval.repairPendingTools(conversationId)"),
        )
    }

    // That a streamed reply merges into the chat as it is by then: TurnWriteBackScenarioTest.
}
