package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 01-P2 pins for the two chat-session edges that are not reachable from the
 * message-level unit harnesses: the failover retry must carry the caller's message range
 * (a regenerate that fails over must REPLACE its target, not append a second answer), and
 * the Stop path's join must itself be non-cancellable so the pending-tool repair always
 * runs even when the caller's scope dies right after Stop.
 */
class ChatLifecycleGuardTest {

    private fun chatServiceSource(): String =
        File("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")

    @Test
    fun `the failover retry carries the original message range`() {
        val src = chatServiceSource()
        val failoverBlock = src
            .substringAfter("failover (\$reason): switching to \$nextName")
            .substringBefore("return")
        assertTrue(
            "the failover retry must reuse the caller's range, not null (ten-lens 01-P2)",
            failoverBlock.contains("messageRange = messageRange"),
        )
    }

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

    @Test
    fun `the reflection retry carries the original message range`() {
        val src = chatServiceSource()
        val reflectionBlock = src
            .substringAfter("is ReflectionPolicy.Outcome.Guidance ->")
            .substringBefore("is ReflectionPolicy.Outcome.GiveUp")
        assertTrue(
            "the reflection retry must reuse the caller's range, not null (ten-lens-2026-10-11 L1D-01)",
            reflectionBlock.contains("messageRange = messageRange"),
        )
    }

    @Test
    fun `the failover retry carries the reflection depth`() {
        val src = chatServiceSource()
        val failoverBlock = src
            .substringAfter("failover (\$reason): switching to \$nextName")
            .substringBefore("return")
        assertTrue(
            "the failover retry must carry reflectionDepth so reflection cannot re-fire per chain link",
            failoverBlock.contains("reflectionDepth = reflectionDepth"),
        )
    }

    /**
     * 2026-11-30: every re-entry of the turn carries the failover, resume and reflection state, so
     * one retry can no longer reset another's budget (a resume went back to the chain's first
     * model; a failover restarted the resume count). The resume-keeps-the-fallback case is a
     * behaviour test (ReentryCountersScenarioTest); the rest need a fast model, a failover chain
     * and a forced stop at once, so their wiring is pinned here.
     */
    @Test
    fun `every re-entry carries the failover, resume and reflection state`() {
        val src = chatServiceSource()
        val counters = listOf(
            "failoverChain = effectiveFailoverChain",
            "failoverIndex = failoverIndex",
            "reflectionDepth = reflectionDepth",
            "reflectionNote = reflectionNote",
            "resumeAttempt = resumeAttempt",
        )
        val blocks = mapOf(
            "compaction retry" to src.substringAfter("messageRange = null,").substringBefore("return"),
            "failover retry" to src.substringAfter("failover (\$reason): switching to \$nextName").substringBefore("return"),
            "resume after a drop" to src.substringAfter("connection dropped; resuming reply").substringBefore("return"),
            "auto-continue after a failed stream" to src.substringAfter("stream dropped mid-reply; continuing it once").substringBefore("return"),
        )
        for ((name, block) in blocks) {
            for (counter in counters) {
                val expected = when {
                    // The failover moves to the next link; the resume and auto-continue count one up.
                    name == "failover retry" && counter.startsWith("failoverIndex") -> "failoverIndex = nextIndex"
                    name != "compaction retry" && name != "failover retry" && counter.startsWith("resumeAttempt") ->
                        "resumeAttempt = resumeAttempt + 1"
                    else -> counter
                }
                assertTrue("the $name must carry `$expected`", block.contains(expected))
            }
        }
        val reflection = src
            .substringAfter("is ReflectionPolicy.Outcome.Guidance ->")
            .substringBefore("is ReflectionPolicy.Outcome.GiveUp")
        for (counter in listOf("failoverChain = effectiveFailoverChain", "failoverIndex = failoverIndex", "resumeAttempt = resumeAttempt")) {
            assertTrue("the reflection retry must carry `$counter`", reflection.contains(counter))
        }
    }

    @Test
    fun `the compaction retry carries the one-shot overrides`() {
        val src = chatServiceSource()
        val block = src
            .substringAfter("messageRange = null,")
            .substringBefore("return")
        assertTrue(
            "the compaction retry must carry maxStepsOverride (ten-lens-2026-10-11 L1D-03)",
            block.contains("maxStepsOverride = maxStepsOverride"),
        )
        assertTrue(
            "the compaction retry must carry modelOverrideId (ten-lens-2026-10-11 L1D-03)",
            block.contains("modelOverrideId = modelOverrideId"),
        )
    }

    @Test
    fun `the streaming collector merges via the CAS helper`() {
        val src = chatServiceSource()
        assertTrue(
            "the streaming collector must re-merge under updateConversationState (ten-lens-2026-10-11 L1D-08)",
            src.contains("updateConversationState(conversationId) { current ->"),
        )
    }
}
