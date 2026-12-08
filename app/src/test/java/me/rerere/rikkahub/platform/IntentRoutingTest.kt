package me.rerere.rikkahub.platform

import java.io.File
import java.util.UUID
import me.rerere.rikkahub.ACTION_OPEN_BACKUP
import me.rerere.rikkahub.ACTION_OPEN_RUNS
import me.rerere.rikkahub.ACTION_OPEN_SCHEDULED_JOBS
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.resolveDeepLinkScreen
import me.rerere.rikkahub.resolveStaticActionScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.1.4 - the pure routing table extracted from RouteActivity:
 * stateless action -> screen and deep-link precedence/validation are unit-testable.
 */
class IntentRoutingTest {

    @Test
    fun `stateless actions map to their screens`() {
        assertEquals(Screen.SettingAgentActivity, resolveStaticActionScreen(ACTION_OPEN_RUNS))
        assertEquals(Screen.SettingScheduledJobs, resolveStaticActionScreen(ACTION_OPEN_SCHEDULED_JOBS))
        assertEquals(Screen.Backup, resolveStaticActionScreen(ACTION_OPEN_BACKUP))
        assertNull(resolveStaticActionScreen(null))
        assertNull(resolveStaticActionScreen("me.rerere.rikkahub.action.UNKNOWN"))
    }

    @Test
    fun `the old translate action opens no page`() {
        assertNull(resolveStaticActionScreen("me.rerere.rikkahub.action.TRANSLATE"))
    }

    @Test
    fun `deep links follow the documented precedence`() {
        // commitments > skills > conversation id
        assertEquals(
            Screen.Commitments,
            resolveDeepLinkScreen(openCommitments = true, openSkills = true, conversationId = null),
        )
        assertEquals(
            Screen.Skills,
            resolveDeepLinkScreen(openCommitments = false, openSkills = true, conversationId = null),
        )
        assertEquals(
            Screen.Journal,
            resolveDeepLinkScreen(openCommitments = false, openSkills = false, conversationId = null, openJournal = true),
        )
        assertEquals(
            Screen.SettingResearch,
            resolveDeepLinkScreen(openCommitments = false, openSkills = false, conversationId = null, openResearch = true),
        )
    }

    @Test
    fun `conversation deep links are validated before navigating`() {
        val id = UUID.randomUUID().toString()
        assertEquals(
            Screen.Chat(id),
            resolveDeepLinkScreen(openCommitments = false, openSkills = false, conversationId = id),
        )
        // An unsafe/absent id must not become a Chat destination (would throw in composition).
        assertNull(resolveDeepLinkScreen(openCommitments = false, openSkills = false, conversationId = "not-a-uuid"))
        assertNull(resolveDeepLinkScreen(openCommitments = false, openSkills = false, conversationId = null))
    }

    @Test
    fun `route activity delegates the decision table instead of inlining it`() {
        val activity = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(activity.contains("resolveStaticActionScreen(intent.action)"))
        assertTrue(activity.contains("resolveDeepLinkScreen("))
        assertFalse("the stateless action table is no longer inlined", activity.contains("ACTION_OPEN_RUNS -> Screen.SettingAgentActivity"))
        assertFalse(
            "deep-link precedence is no longer inlined",
            activity.contains("EXTRA_OPEN_COMMITMENTS, false) -> Screen.Commitments"),
        )
        val routes = repoFile("app/src/main/java/me/rerere/rikkahub/IntentRoutes.kt")
        assertTrue("routing table has its own file", routes.isFile)
        assertTrue(routes.readText().replace("\r\n", "\n").contains("internal fun resolveDeepLinkScreen("))
    }

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }
}
