package me.rerere.rikkahub.subagent

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the audit-I3 telemetry wiring end to end: the engine sets the run's declared
 * `max_trips` as a per-conversation step override around the child turn and clears it in
 * the finally; the chat loop reads that override when starting generation. Before this,
 * `max_trips` was parsed, stored, and silently ignored (the child ran under the app-global
 * cap), and trip_count / tokens_in / tokens_out had no writer at all.
 */
class SubAgentTelemetryWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `engine sets and clears the per-run step override around the child turn`() {
        // The engine arms and disarms the child through SubAgentChildGate, the same code a resume uses.
        val source = repoFile("app/src/main/java/me/rerere/rikkahub/subagent/SubAgentEngine.kt").readText().replace("\r\n", "\n")
        assertTrue(source.contains("SubAgentChildGate.arm(runConversation.id, childScope)"))
        assertTrue(source.contains("SubAgentChildGate.disarm(runConversation.id)"))
        val gate = repoFile("app/src/main/java/me/rerere/rikkahub/subagent/SubAgentOverlay.kt").readText().replace("\r\n", "\n")
        assertTrue(gate.contains("ToolRuntimeLimits.setConversationMaxToolSteps(conversationId.toString(), scope.plan.maxTrips)"))
        assertTrue(gate.contains("ToolRuntimeLimits.clearConversationMaxToolSteps(conversationId.toString())"))
    }

    @Test
    fun `chat loop reads the per-conversation step limit`() {
        val source = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(source.contains(".effectiveMaxToolSteps(conversationId.toString())"))
    }

    @Test
    fun `engine records child telemetry before the terminal branch`() {
        val source = repoFile("app/src/main/java/me/rerere/rikkahub/subagent/SubAgentEngine.kt").readText().replace("\r\n", "\n")
        val afterWait = source.substringAfter("val timedOut = finishSubAgentWait(")
        val body = afterWait.substringBefore("if (timedOut)")
        assertTrue(body.contains("stampChildUsage(runId, runConversation.id)"))
        val stamp = source.substringAfter("private suspend fun stampChildUsage(").substringBefore("\n    }\n")
        assertTrue(stamp.contains("childTelemetry(selected)"))
        assertTrue(stamp.contains("it.copy(tripCount = trips, tokensIn = tokensIn, tokensOut = tokensOut)"))
        assertTrue(stamp.contains("SubAgentBudget.metadataWithUsage("))
    }

    @Test
    fun `a cancelled or failed run still stamps its usage`() {
        // Without the stamp a Stopped or crashed child's tokens left the daily budget at the
        // next refresh: the ledger row carried no usage, so the baseline forgot them.
        val source = repoFile("app/src/main/java/me/rerere/rikkahub/subagent/SubAgentEngine.kt").readText().replace("\r\n", "\n")
        val catchBody = source.substringAfter("Log.w(TAG, \"sub-agent run failed\", t)").substringBefore("} finally {")
        val guarded = catchBody.substringAfter("withContext(NonCancellable) {")
        val stamp = guarded.indexOf("stampChildUsage(runId, c.id)")
        val terminal = guarded.indexOf("markTerminal(runId, terminal")
        val notify = guarded.indexOf("notifyParentIfBackground(parentChatId, registry.get(runId), parentNotPresent)")
        assertTrue("the catch stamps usage under NonCancellable", stamp >= 0)
        assertTrue("the stamp lands before markTerminal drops the ledger id", stamp < terminal)
        assertTrue("markTerminal comes before the registry read shouldNotifyParent sees", terminal in 0 until notify)
    }

    @Test
    fun `a team's wait counts on the clock the tool envelope cancels by`() {
        // The envelope's end was wall-clock while its timeout is monotonic: a clock stepped back
        // (network time, a manual change) stretched the team's wait past the real cancel, which
        // then stopped every member and lost the work that had finished.
        val loop = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt")
        assertTrue(
            me.rerere.rikkahub.testsupport.SourcePin.contains(
                loop,
                "val envelopeEndsAtElapsedMs = envelopeMs.takeIf { it > 0L }?.let { android.os.SystemClock.elapsedRealtime() + it }",
            ),
        )
        val engine = me.rerere.rikkahub.testsupport.SourcePin.text("app/src/main/java/me/rerere/rikkahub/subagent/SubAgentEngine.kt")
        assertTrue(
            me.rerere.rikkahub.testsupport.SourcePin.contains(
                engine,
                "teamForegroundWaitMs(envelopeEndsAtElapsedMs, android.os.SystemClock.elapsedRealtime())",
            ),
        )
    }
}
