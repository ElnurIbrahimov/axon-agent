package me.rerere.rikkahub.subagent

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 03-P2 - the pre-try setup of executeRun (settings read, conversation insert +
 * init, limits, scopes) now runs INSIDE the run's guard: a throw there must land in the
 * same catch (markTerminal FAILED/CANCELLED) and finally (cleanup + clearJob) as a
 * steady-state failure, instead of leaking a RUNNING row and a quota slot forever.
 * Source-pinned: the engine's collaborators (ChatService is a concrete class) are not
 * JVM-fakeable in this module, matching SubAgentTelemetryWiringTest's convention.
 */
class SubAgentSetupGuardTest {

    private fun engineSource(): String =
        File("src/main/java/me/rerere/rikkahub/subagent/SubAgentEngine.kt").readText().replace("\r\n", "\n")

    @Test
    fun `setup runs inside the guard, before the steady-state body`() {
        val source = engineSource()
        val between = source
            .substringAfter("ledgerIds[runId]?.let { agentRunRepo.setStatus(it, AgentRunStatus.running) }")
            .substringBefore("val parentAsstUuid")
        assertTrue("no unguarded fault surface between the RUNNING flip and the try", between.contains("try {"))
        assertTrue("the conversation handle for the finally is declared outside the try", source.contains("var conv: Conversation? = null"))
    }

    @Test
    fun `every setup step is inside the guarded body`() {
        val source = engineSource()
        val guarded = source
            .substringAfter("var conv: Conversation? = null")
            .substringBefore("Log.w(TAG, \"sub-agent run failed\", t)")
        assertTrue("settings read", guarded.contains("val settings = settingsStore.settingsFlowRaw.first()"))
        assertTrue("conversation insert", guarded.contains("conversationRepo.insertConversation(runConversation)"))
        assertTrue("chat init", guarded.contains("chatService.initializeConversation(runConversation.id)"))
        assertTrue("tool scopes, through the gate", guarded.contains("SubAgentChildGate.arm(runConversation.id, childScope)"))
    }

    @Test
    fun `the finally always clears the job and only cleans a created conversation`() {
        val source = engineSource()
        val tail = source
            .substringAfter("Log.w(TAG, \"sub-agent run failed\", t)")
            .substringBefore("private suspend fun markTerminal")
        assertTrue(tail.contains("conv?.let { runConversation ->"))
        assertTrue(tail.contains("registry.clearJob(runId)"))
    }
}
