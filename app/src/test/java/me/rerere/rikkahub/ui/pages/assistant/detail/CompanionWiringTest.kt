package me.rerere.rikkahub.ui.pages.assistant.detail

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pins the Companion section wiring: route registered, detail row navigates, store API present. */
class CompanionWiringTest {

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
    fun `companion route is defined and routed to the new page`() {
        val activity = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(activity.contains("data class AssistantCompanion(val id: String) : Screen"))
        assertTrue(activity.contains("entry<Screen.AssistantCompanion> { key ->"))
        assertTrue(activity.contains("AssistantCompanionPage(key.id)"))
    }

    @Test
    fun `assistant detail navigates to the companion section`() {
        val detail = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/assistant/detail/AssistantDetailPage.kt").readText().replace("\r\n", "\n")
        assertTrue(detail.contains("navController.navigate(Screen.AssistantCompanion(id))"))
        assertTrue(detail.contains("HugeIcons.InLove"))
        assertTrue(detail.contains("R.string.assistant_page_tab_companion"))
    }

    @Test
    fun `store exposes the flow and clear used by the page`() {
        val store = repoFile("app/src/main/java/me/rerere/rikkahub/data/companion/CompanionStore.kt").readText().replace("\r\n", "\n")
        assertTrue(store.contains("fun recordFlow(assistantId: String)"))
        assertTrue(store.contains("suspend fun clear(assistantId: String)"))
    }

    @Test
    fun `strip runs through ChatService under the persistence mutex`() {
        val worker = repoFile("app/src/main/java/me/rerere/rikkahub/service/CronJobWorker.kt").readText().replace("\r\n", "\n")
        // The worker must NOT write the strip directly to the repo: the post-done aux
        // saves (suggestions/title) rewrite full session snapshots right after the
        // generation job clears and reverted the DB-only strip on device. It must route
        // through ChatService, which persists under the persistence mutex.
        // 2026-10-29 - the companion check-in was removed; its strip call must NOT come back.
        assertFalse(worker.contains("stripCompanionCheckInPrompt"))
        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertFalse(service.contains("stripCompanionCheckInPrompt"))
        // I8.3 - the strip body moved to ChatConversationMutationController.
        val mutation = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatConversationMutationController.kt").readText().replace("\r\n", "\n")
        assertTrue(mutation.contains("persistConversationSnapshot(conversationId, stripped)"))
        // Write-through to the live session is the point of the fix.
        assertTrue(mutation.contains("sessions[conversationId]?.let { it.state.value = stripped }"))
    }
}
