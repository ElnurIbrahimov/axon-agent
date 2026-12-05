package me.rerere.rikkahub.ui.pages.runs

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Run Center's entry points beyond the settings row: the foreground-generation
 * notification action ("Agent activity"), the RouteActivity intent hook it uses, and the
 * Doctor row (maint.agent_runs) with its OpenAppRoute fix target.
 */
class RunCenterWiringTest {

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
    fun `foreground notification offers an open-runs action routed by the activity`() {
        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatGenerationForegroundService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("buildRunsPendingIntent()"))
        assertTrue(service.contains("R.string.notification_open_runs"))

        val activity = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(activity.contains("ACTION_OPEN_RUNS = \"me.rerere.rikkahub.action.OPEN_RUNS\""))
        assertTrue(activity.contains("resolveStaticActionScreen(intent.action)"))
        val routes = repoFile("app/src/main/java/me/rerere/rikkahub/IntentRoutes.kt").readText().replace("\r\n", "\n")
        assertTrue(routes.contains("ACTION_OPEN_RUNS -> Screen.SettingAgentActivity"))
    }

    @Test
    fun `doctor row counts ledger rows and opens the activity screen`() {
        val checks = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/doctor/DoctorChecks.kt").readText().replace("\r\n", "\n")
        assertTrue(checks.contains("runActivityChecks()"))
        assertTrue(checks.contains("agentRunRepository: AgentRunRepository? = null"))
        assertTrue(checks.contains("routeKey = AppRouteKey.SettingAgentActivity"))

        val models = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/doctor/DoctorModels.kt").readText().replace("\r\n", "\n")
        assertTrue(models.contains("SettingAgentActivity,"))

        val screen = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/setting/doctor/DoctorScreen.kt").readText().replace("\r\n", "\n")
        assertTrue(screen.contains("AppRouteKey.SettingAgentActivity -> Screen.SettingAgentActivity"))
    }

    @Test
    fun `rows are tappable and cancel routes through the capability-aware entry point`() {
        // improvement I5.1
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/runs/RunsPage.kt").readText().replace("\r\n", "\n")
        assertTrue("whole row opens when it has a destination", page.contains("Modifier.clickable(onClick = onOpen)"))
        assertTrue(
            "cancel wired to the routing entry point",
            page.contains("vm.cancelRun(run) {") && page.contains("staleRunLabel"),
        )
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/runs/RunsViewModel.kt").readText().replace("\r\n", "\n")
        assertTrue("research cancel stops the owning conversation", vm.contains("chatService.stopGeneration(conversationId)"))
        val format = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/runs/RunsFormat.kt").readText().replace("\r\n", "\n")
        assertTrue("terminal rows without a finish time freeze at the last update", format.contains("elapsedEndMs"))
    }
}