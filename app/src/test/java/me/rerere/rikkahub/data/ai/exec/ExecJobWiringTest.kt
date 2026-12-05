package me.rerere.rikkahub.data.ai.exec

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-29 P4 - the ledger is only worth anything if the surfaces actually write to it.
 *
 * :app unit tests here are plain JUnit, so a Context-backed store cannot be constructed; the honest
 * way to pin this is the repo's existing idiom for wiring that needs Android - read the source and
 * assert the call is there. These are not style checks: each one is a feature that silently does
 * nothing if the line is removed (a job nobody records is a job nobody can read or stop).
 */
class ExecJobWiringTest {

    /** Walk up to the Gradle root, the same way the repo's other source-scan pins do. */
    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) return dir
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun src(path: String) = File(repoRoot(), path).readText().replace("\r\n", "\n")

    private val localTools = src("app/src/main/java/me/rerere/rikkahub/data/ai/tools/LocalTools.kt")
    private val termuxTool = src("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/TermuxTool.kt")
    private val sessionTool = src("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/TermuxSessionTool.kt")
    private val policy = src("app/src/main/java/me/rerere/rikkahub/data/ai/tools/ToolPolicyMetadata.kt")
    private val app = src("app/src/main/java/me/rerere/rikkahub/AxonApp.kt")

    @Test
    fun theThreeJobToolsAreRegistered() {
        assertTrue(localTools.contains("execJobsListTool(context, invocationContext)"))
        assertTrue(localTools.contains("execJobReadTool(context, invocationContext)"))
        assertTrue(localTools.contains("execJobStopTool(context, invocationContext)"))
    }

    @Test
    fun theToolsAreClassified() {
        // An unclassified tool fails closed (denied), so a missing row is a broken feature.
        assertTrue(policy.contains("\"exec_jobs_list\" to ToolPolicyClass.READ_ONLY"))
        assertTrue(policy.contains("\"exec_job_read\" to ToolPolicyClass.READ_ONLY"))
        assertTrue(policy.contains("\"exec_job_stop\" to ToolPolicyClass.WRITE_LOCAL"))
    }

    @Test
    fun theLedgerIsInitialisedAtBoot() {
        assertTrue(app.contains("startExecJobLedger()"))
        assertTrue(app.contains("ExecJobs.init(store)"))
    }

    @Test
    fun aOneShotTermuxRunIsRecorded() {
        assertTrue(termuxTool.contains("recordTermuxStart("))
        assertTrue(termuxTool.contains("ExecSurface.TERMUX_ONESHOT"))
    }

    @Test
    fun aDetachedRunKeepsItsOutput() {
        // The regression: `background=true` used to redirect to /dev/null, so the work left no trace.
        assertTrue(termuxTool.contains("wrapDetachedToLog("))
        assertTrue(termuxTool.contains("detachedLogPathFor(jobId)"))
    }

    @Test
    fun aSessionIsRecordedAndFinished() {
        assertTrue(sessionTool.contains("ExecSurface.TERMUX_SESSION"))
        assertTrue(sessionTool.contains("remoteLogPath = TermuxSessionLog.pathFor(name)"))
        assertTrue(sessionTool.contains("finishByHandle("))
    }

    @Test
    fun stoppingASessionGoesThroughTheSameKillPathAsTheTool() {
        val tools = src("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/ExecJobTools.kt")
        assertTrue(tools.contains("\"kill-session\""))
        // and clears the pending typed line, exactly like termux_session_kill does
        assertTrue(tools.contains("termuxLineBuffer.invalidate(handle)"))
    }
}
