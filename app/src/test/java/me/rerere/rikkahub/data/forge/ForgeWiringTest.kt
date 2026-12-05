package me.rerere.rikkahub.data.forge

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Forge round - cross-file wiring pins. The engine/worker/UI seams cannot be exercised
 * without a live model, so the contracts are pinned by source scan (same pattern as
 * MediaGenToolsWiringTest and RunJsEnabledSkillsWiringTest).
 */
class ForgeWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${System.getProperty("user.dir")}")
    }

    private fun main(rel: String) = repoFile("app/src/main/java/me/rerere/rikkahub/$rel").readText().replace("\r\n", "\n")

    @Test
    fun `worker runs only when enabled unless invoked manually`() {
        val worker = main("service/ForgeWorker.kt")
        assertTrue(worker.contains("if (!manual && !settings.forgeEnabled) return Result.success()"))
        assertTrue("manual runs must bypass the toggle", worker.contains("KEY_MANUAL"))
        assertTrue("periodic registration must be unique + KEEP", worker.contains("enqueueUniquePeriodicWork"))
        assertTrue("manual registration must not stack", worker.contains("ExistingWorkPolicy.KEEP"))
    }

    @Test
    fun `app start syncs the periodic registration with the toggle`() {
        val app = main("AxonApp.kt")
        assertTrue(app.contains("startForgeWorkerIfEnabled()"))
        assertTrue(app.contains("ForgeWorker.schedule(this@AxonApp)"))
        assertTrue(app.contains("ForgeWorker.cancel(this@AxonApp)"))
    }

    @Test
    fun `engine is registered and proposes without installing`() {
        val module = main("di/AppModule.kt")
        assertTrue(module.contains("me.rerere.rikkahub.data.forge.ForgeEngine("))

        val engine = main("data/forge/ForgeEngine.kt")
        assertTrue("mining window is 30 days", engine.contains("MINING_WINDOW_DAYS = 30"))
        assertTrue("passes serialize", engine.contains("runMutex.withLock"))
        assertTrue("draft runs headless", engine.contains("HeadlessConversations.mark(conv.id)"))
        assertTrue("test phase uses the sandbox harness", engine.contains("SkillTestRunner("))
        assertTrue("staging happens through the store", engine.contains("ForgeStore.saveProposal("))
        assertFalse("engine must not install skills itself", engine.contains("saveSkillFilesAtomically"))
    }

    @Test
    fun `skills page surfaces the foundry with approve and reject`() {
        val page = main("ui/pages/extensions/skills/SkillsPage.kt")
        assertTrue(page.contains("ForgeSection("))
        assertTrue(page.contains("onApprove = { vm.approveForge(it) }"))
        assertTrue(page.contains("onReject = vm::rejectForge"))

        val vm = main("ui/pages/extensions/skills/SkillsVM.kt")
        assertTrue(vm.contains("ForgeApplier.approve("))
        assertTrue(vm.contains("ForgeApplier.reject("))
        assertTrue("approve must refresh the installed list", vm.contains("-> loadSkills()"))
        // dig 09 F4 - approve-time collision gate: the conflict asks first, replace is explicit.
        assertTrue(vm.contains("replaceExisting"))
        assertTrue(vm.contains("NEEDS_REPLACE_CONFIRMATION"))
    }

    @Test
    fun `approval installs through the atomic skill writer with provenance`() {
        val applier = main("data/forge/ForgeApplier.kt")
        assertTrue(applier.contains("saveSkillFilesAtomically("))
        assertTrue(applier.contains("FORGE_META_FILE"))
        assertTrue(applier.contains("ForgeStore.recordHistory("))
        assertTrue(applier.contains("ForgeStore.removePending("))
    }
}
