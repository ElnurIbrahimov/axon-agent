package me.rerere.rikkahub.ui.activity

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wiring of the quick-action gate (security round P3-1). The decisions themselves (which
 * actions are gated, who passes, the locked-phone refusal, the trampoline not exported) are
 * behaviour-tested in security/QuickActionGatePolicyTest; this file only checks that the
 * router and our own surfaces use them.
 */
class QuickActionGateTest {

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
    fun `the router asks the gate, with the nonce claimed before the caller check`() {
        val route = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(route.contains("if (quickActionRefused(action, ownSurfaceLaunch, trustedCaller)) {"))
        assertTrue(route.contains("getSystemService(KeyguardManager::class.java).blocksScreenContext()"))
        val claim = route.indexOf("val ownSurfaceLaunch = QuickActionHandoff.claim(")
        val trust = route.indexOf("val trustedCaller = newIntentTrust.remove(intent) ?: isTrustedQuickActionCaller()")
        assertTrue(claim in 0 until trust)
    }

    @Test
    fun `own surfaces start through the gateway with the in-process handoff`() {
        for (screen in listOf(
            "app/src/main/java/me/rerere/rikkahub/service/NewChatTileService.kt",
            "app/src/main/java/me/rerere/rikkahub/service/ClipboardTileService.kt",
            "app/src/main/java/me/rerere/rikkahub/service/ScreenContextTileService.kt",
            "app/src/main/java/me/rerere/rikkahub/service/VoiceTileService.kt",
            "app/src/main/java/me/rerere/rikkahub/widget/QuickAskWidgetProvider.kt",
        )) {
            assertTrue(screen, repoFile(screen).readText().replace("\r\n", "\n").contains("QuickActionGatewayActivity::class.java"))
        }
        val quickAsk = repoFile("app/src/main/java/me/rerere/rikkahub/ui/activity/QuickAskActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(quickAsk.contains("QuickActionHandoff.arm(ACTION_VOICE)"))
        assertTrue(quickAsk.contains("QuickActionHandoff.arm(ACTION_QUICK_ASK)"))
    }

    @Test
    fun `external run chat opens the pre-filled quick ask`() {
        val route = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(route.contains("const val EXTRA_QUICK_ASK_PREFILL"))
        val ea = repoFile("app/src/main/java/me/rerere/rikkahub/automation/ExternalAutomationActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(ea.contains("QuickAskActivity::class.java"))
        assertTrue(ea.contains("EXTRA_QUICK_ASK_PREFILL"))
        assertTrue("the old terminal branch must be gone", !ea.contains("not_implemented_in_v1"))
    }
}
