package me.rerere.rikkahub

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deep-10 C01/C02 pins:
 * - every boot/worker consumer that can touch restored state awaits the restore gate
 *   before its first store access (the staged-restore install must settle first);
 * - fresh-process settings reads go through the load-guarded settingsFlowRaw, never the
 *   dummy-seeded settingsFlow placeholder.
 */
class BootRestoreGateCoverageTest {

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

    private fun src(relative: String) = repoFile(relative).readText().replace("\r\n", "\n")

    @Test
    fun `boot consumers await the restore gate`() {
        val app = src("app/src/main/java/me/rerere/rikkahub/AxonApp.kt")
        val awaits = Regex(Regex.escape("bootRestoreGate.await()")).findAll(app).count()
        assertTrue("expected >= 13 gate awaits, found $awaits", awaits >= 13)
        assertTrue(app.contains("bootRestoreGate.complete(Unit)"))
        // the deferral path for main-thread-only initializers must stay wired
        assertEquals(2, Regex(Regex.escape("deferUntilRestoredOnMain {")).findAll(app).count())
    }

    /**
     * Wave 4: the pre-upgrade copy of an older database is kept whatever the staged restore came to
     * (installed, nothing staged, dropped as stale, refused or rolled back), before the gate opens
     * and Room upgrades the file. It used to run only when the restore step returned normally.
     */
    @Test
    fun `the pre-upgrade copy is kept whatever the restore came to`() {
        val app = src("app/src/main/java/me/rerere/rikkahub/AxonApp.kt")
        val boot = app.substringAfter("BackupManager.applyPendingRestore(this@AxonApp, JsonInstant)").substringBefore("bootRestoreGate.complete(Unit)")
        val tryBody = boot.substringBefore("} catch (")
        val afterCatches = boot.substringAfterLast("} finally {")
        assertTrue("not only on a normal return:\n$tryBody", !tryBody.contains("keepPreUpgradeCopy()"))
        assertTrue("after every outcome, before the gate:\n$afterCatches", afterCatches.contains("keepPreUpgradeCopy()"))
    }

    @Test
    fun `fresh-process entries await the restore gate`() {
        for (relative in listOf(
            "app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt",
            "app/src/main/java/me/rerere/rikkahub/service/AutoSnapshotWorker.kt",
            "app/src/main/java/me/rerere/rikkahub/service/ForgeWorker.kt",
            "app/src/main/java/me/rerere/rikkahub/service/CommitmentNudgeWorker.kt",
            "app/src/main/java/me/rerere/rikkahub/service/TelegramBotHealthWorker.kt",
            "app/src/main/java/me/rerere/rikkahub/service/CronBootReceiver.kt",
            "app/src/main/java/me/rerere/rikkahub/automation/ExternalAutomationDispatcher.kt",
            // deep-20 C11 - OS-callback service; a notification during the restore
            // window used to construct the restored stores mid-swap.
            "app/src/main/java/me/rerere/rikkahub/service/RikkaNotificationListenerService.kt",
            // deep-20 C26 - the remaining boot-capable workers.
            "app/src/main/java/me/rerere/rikkahub/workflow/trigger/WorkflowTimeCronWorker.kt",
            "app/src/main/java/me/rerere/rikkahub/workflow/trigger/CalendarSoonTrigger.kt",
            "app/src/main/java/me/rerere/rikkahub/videogen/VideoGenPollWorker.kt",
        )) {
            assertTrue(relative, src(relative).contains("bootRestoreGate.await()"))
        }
    }

    @Test
    fun `fresh-process settings reads are load-guarded`() {
        for (relative in listOf(
            "app/src/main/java/me/rerere/rikkahub/AxonApp.kt",
            "app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt",
            "app/src/main/java/me/rerere/rikkahub/service/AutoSnapshotWorker.kt",
            "app/src/main/java/me/rerere/rikkahub/service/ForgeWorker.kt",
            "app/src/main/java/me/rerere/rikkahub/service/CommitmentNudgeWorker.kt",
            "app/src/main/java/me/rerere/rikkahub/automation/ExternalAutomationDispatcher.kt",
            "app/src/main/java/me/rerere/rikkahub/data/sync/AutoSnapshotRunner.kt",
            // deep-20 C26 - placeholder reads produced phantom FAILED fires and wrong
            // assistant resolutions on cold start.
            "app/src/main/java/me/rerere/rikkahub/workflow/execution/WorkflowEngine.kt",
            "app/src/main/java/me/rerere/rikkahub/data/forge/ForgeEngine.kt",
            "app/src/main/java/me/rerere/rikkahub/workflow/trigger/NotificationConditionEvaluatorImpl.kt",
        )) {
            val text = src(relative)
            assertEquals(
                "$relative must not read the pre-load settingsFlow placeholder",
                0,
                Regex(Regex.escape("settingsFlow.first()")).findAll(text).count(),
            )
            assertEquals(
                "$relative must not read the pre-load settingsFlow placeholder",
                0,
                Regex(Regex.escape("settingsFlow.value")).findAll(text).count(),
            )
        }
    }

    /**
     * The fixed list above only covered the files someone remembered. The placeholder that
     * settingsFlow starts with has no assistants, providers or models, so code that snapshots it
     * before the first disk read acts on factory defaults (the wrong assistant, no model, a
     * phantom failure). Outside the UI, which simply recomposes, nothing may take that snapshot:
     * chat code waits with loadedSettings, everything else reads settingsFlowRaw.
     */
    @Test
    fun `no code outside the UI snapshots the settings placeholder`() {
        val root = repoFile("app/src/main/java/me/rerere/rikkahub")
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filterNot { it.invariantSeparatorsPath.contains("/rikkahub/ui/") }
            .flatMap { file ->
                file.readLines().mapIndexedNotNull { i, line ->
                    if (line.contains("settingsFlow.first()")) "${file.relativeTo(root).invariantSeparatorsPath}:${i + 1}" else null
                }
            }
            .toList()
        assertEquals(emptyList<String>(), offenders)
    }

    @Test
    fun `the database provider and the first composition await the gate`() {
        // audit-2026-10-27 3.1/3.2 - the staged restore renames the database file, so both the
        // DI provider and the first composition must wait for it. The gate existed and had 35
        // await sites; these two - the ones that actually open Room and reach every DAO - did not.
        val di = src("app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt")
        val create = di.indexOf("AppDatabaseFactory.create")
        assertTrue("AppDatabaseFactory.create not found", create > 0)
        val singleStart = di.lastIndexOf("single {", create)
        val providerBlock = di.substring(singleStart, create)
        assertTrue(
            "the AppDatabase single must await the restore gate before opening Room",
            providerBlock.contains("bootRestoreGate.await()"),
        )

        val gate = src("app/src/main/java/me/rerere/rikkahub/ui/components/RestoreGate.kt")
        assertTrue("RestoreGate must await the restore gate", gate.contains("bootRestoreGate.await()"))
        val route = src("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt")
        assertTrue(
            "the routes must compose inside RestoreGate",
            route.contains("RestoreGate {"),
        )
    }

    /**
     * The database provider used to open Room after 10 seconds whatever the restore was doing, so
     * a big restore or the pre-update safety copy could lose that session's writes or damage the
     * chats file. It now waits for the gate itself; AxonApp completes it on every outcome. The
     * main-thread callers that reach the database are gated, so the open wait cannot freeze them.
     */
    @Test
    fun `the database waits for the gate without a time limit and main-thread callers are gated`() {
        val di = src("app/src/main/java/me/rerere/rikkahub/di/DataSourceModule.kt")
        val create = di.indexOf("AppDatabaseFactory.create")
        val providerBlock = di.substring(di.lastIndexOf("single {", create), create)
        assertTrue(providerBlock.contains("bootRestoreGate.await()"))
        assertTrue("no time limit on the wait:\n$providerBlock", !providerBlock.contains("withTimeout"))
        assertTrue("the old 10-second cap is gone", !di.contains("DB_RESTORE_GATE_WAIT_MS"))

        // The overlay screens that read chats compose inside the gate.
        for (relative in listOf(
            "app/src/main/java/me/rerere/rikkahub/ui/activity/AssistActivity.kt",
            "app/src/main/java/me/rerere/rikkahub/ui/activity/QuickAskActivity.kt",
        )) {
            assertTrue(relative, src(relative).contains("RestoreGate {"))
        }

        // The Stop tile reads the chat service on the main thread: it does nothing before the gate.
        val tile = src("app/src/main/java/me/rerere/rikkahub/service/StopAgentTileService.kt")
        val onClick = tile.substringAfter("override fun onClick() {").substringBefore("scope.launch {")
        assertTrue("onClick returns before the gate:\n$onClick", onClick.contains("if (!bootRestoreGate.isCompleted) return"))
        val refresh = tile.substringAfter("private fun refreshState() {").substringBefore("workflowEngine.")
        assertTrue("refreshState returns before the gate:\n$refresh", refresh.contains("if (!bootRestoreGate.isCompleted) return"))

        // The widget draws without its live rows until the gate opens, then draws again.
        val widget = src("app/src/main/java/me/rerere/rikkahub/widget/QuickAskWidgetProvider.kt")
        val snapshot = widget.substringAfter("private suspend fun widgetSnapshot(context: Context): WidgetSnapshot? {")
            .substringBefore("get<ChatService>()")
        assertTrue("no database read before the gate:\n$snapshot", snapshot.contains("if (!bootRestoreGate.isCompleted) return null"))
        val update = widget.substringAfter("override fun onUpdate(").substringBefore("Dispatchers.IO")
        assertTrue("redrawn once the gate opens:\n$update", update.contains("bootRestoreGate.await()") && update.contains("notifyStateChanged("))

        // A long wait says what is happening.
        val gate = src("app/src/main/java/me/rerere/rikkahub/ui/components/RestoreGate.kt")
        assertTrue(gate.contains("R.string.restore_gate_getting_ready"))
    }
}
