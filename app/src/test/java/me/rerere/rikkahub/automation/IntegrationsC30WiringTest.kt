package me.rerere.rikkahub.automation

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C30 (L17) pins: widget load-guarded read, dispatcher RUN_CHAT ack, Termux
 * timeout honesty, WebServerManager restart sequencing, WebApiModule load-guarded auth.
 */
class IntegrationsC30WiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun src(relative: String) = repoFile(relative).readText().replace("\r\n", "\n")

    @Test
    fun `widget reads are load-guarded`() {
        val widget = src("app/src/main/java/me/rerere/rikkahub/widget/QuickAskWidgetProvider.kt")
        assertTrue(widget.contains("settingsFlowRaw.first()"))
        assertTrue(!widget.contains("settingsFlow.first()"))
    }

    @Test
    fun `run chat is accepted through the dispatcher`() {
        val dispatcher = src("app/src/main/java/me/rerere/rikkahub/automation/ExternalAutomationDispatcher.kt")
        assertTrue(dispatcher.contains("suspend fun acceptChatPrefill("))
        assertTrue(dispatcher.contains("sendCallback(returnAction, returnPackage, requestId, \"accepted\", null)"))
        assertTrue("kdoc told the truth this time", dispatcher.contains("RUN_CHAT\n *    never auto-sends"))
    }

    @Test
    fun runTaskFreeTextGetsNoPins() {
        // A free-text RUN_TASK is a fresh headless chat: no job, so no pins, ever.
        val dispatcher = src("app/src/main/java/me/rerere/rikkahub/automation/ExternalAutomationDispatcher.kt")
        val runHeadless = Regex("internal suspend fun runHeadless\\([\\s\\S]*?\\n    }\\n").find(dispatcher)!!.value
        listOf("applyJobPins", "grantTool", "grantToolName", "markSealed", "pinnedCalls", "Pinned").forEach {
            assertTrue("RUN_TASK must not reach $it", !runHeadless.contains(it))
        }
        assertTrue(runHeadless.contains("HeadlessConversations.mark(conv.id)"))
        // RUN_JOB fires the job's own run, which is where its pins are given.
        assertTrue(dispatcher.contains("const val ACTION_RUN_JOB = \"me.rerere.rikkahub.RUN_JOB\""))
        val receiver = src("app/src/main/java/me/rerere/rikkahub/automation/ExternalAutomationReceiver.kt")
        assertTrue(receiver.contains("ExternalAutomationDispatcher.ACTION_RUN_JOB ->"))
        val manifest = src("app/src/main/AndroidManifest.xml")
        assertTrue(manifest.split("me.rerere.rikkahub.RUN_JOB").size - 1 == 2)
        // Both entry points hand RUN_JOB the token it presented; dispatchJob refuses without it
        // (ExternalJobRunnerTest.runJobFromTrustedPackageWithoutTokenRefused).
        val activity = src("app/src/main/java/me/rerere/rikkahub/automation/ExternalAutomationActivity.kt")
        assertTrue(activity.contains("dispatcher.dispatchJob(jobId, presentedToken,"))
        assertTrue(receiver.contains("dispatcher.dispatchJob(jobId, presentedToken,"))
        assertTrue(dispatcher.contains("if (!runJobTokenPresented(config.token(), presentedToken))"))
        // The runner reads the real pause (ExternalJobRunnerTest.runJobRefusedWhilePaused drives
        // the rule with its own lambda): the stored settings, not a default.
        val di = src("app/src/main/java/me/rerere/rikkahub/di/AppModule.kt")
        assertTrue(di.contains("paused = { me.rerere.rikkahub.service.automationsPaused(settingsStore.settingsFlowRaw.first()) },"))
    }

    @Test
    fun `termux timeout notes the command may still run`() {
        val termux = src("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/TermuxTool.kt")
        assertTrue(termux.contains("may still be running"))
    }

    @Test
    fun `web server restart is one sequenced coroutine`() {
        val wsm = src("app/src/main/java/me/rerere/rikkahub/web/WebServerManager.kt")
        assertTrue(wsm.contains("private suspend fun startInternal("))
        assertTrue(wsm.contains("private suspend fun stopInternal()"))
        assertTrue(Regex("stopInternal\\(\\)\\s+startInternal\\(\\+\\+nextStartId").containsMatchIn(wsm))
        val restartBody = Regex("fun restart\\b[\\s\\S]{0,600}?\\n    }").find(wsm)!!.value
        assertTrue("restart must not call the fire-and-forget pair", !restartBody.contains("stop()\n        start("))
    }

    @Test
    fun `web auth reads are load-guarded`() {
        val wam = src("app/src/main/java/me/rerere/rikkahub/web/WebApiModule.kt")
        // Audit 2026-10-18 P0.6.8 - the per-request gate moved to WebAuthGate.kt behind a
        // password provider; the provider (and the login route) must keep reading the
        // load-guarded flow, never the placeholder-valued settings flow.
        assertTrue(wam.contains("passwordProvider = { settingsStore.settingsFlowRaw.first().webServerAccessPassword }"))
        assertTrue(!wam.contains("settingsStore.settingsFlow.value"))
        val guarded = wam.split("settingsFlowRaw.first()").size - 1
        assertTrue("both auth sites guarded (found $guarded)", guarded >= 2)
        val gate = src("app/src/main/java/me/rerere/rikkahub/web/WebAuthGate.kt")
        assertTrue("the extracted gate keeps the load-guarded contract", gate.contains("passwordProvider()"))
    }
}
