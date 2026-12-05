package me.rerere.rikkahub.ui.pages.chat

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA plan 6.1 - wiring pins for "ask the panel": the ChatService runner asks up to
 * three models in parallel, the VM picks configured models and holds the sheet state,
 * and the chat top bar opens the sheet.
 */
class PanelWiringTest {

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
    fun `service runs the panel in parallel with bounds`() {
        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("suspend fun askPanel(prompt: String, modelIds: List<Uuid>): List<PanelAnswer>"))
        // I8.3 - the askPanel body moved to ChatConversationMutationController.
        val mutations = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatConversationMutationController.kt").readText().replace("\r\n", "\n")
        assertTrue(mutations.contains("async(Dispatchers.IO)"))
        assertTrue(service.contains("PANEL_MAX_MODELS"))
        assertTrue(service.contains("data class PanelAnswer(val model: String, val text: String?, val error: String?)"))
    }

    @Test
    fun `view model picks models and exposes panel state`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("val panelState = MutableStateFlow<PanelState?>(null)"))
        assertTrue(vm.contains("private fun panelModelPicks(settings: Settings): List<Uuid>"))
        assertTrue(vm.contains("settings.providers"))
        assertTrue(vm.contains("chatService.askPanel(prompt, modelIds)"))
    }

    @Test
    fun `top bar opens the sheet`() {
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("onAskPanel: () -> Unit,"))
        assertTrue(page.contains("vm.preparePanel(prompt)"))
        assertTrue(page.contains("chat_panel_needs_prompt"))
        assertTrue(page.contains("PanelSheet(state = panel, onFollowUp = { vm.panelFollowUp(it) }, onDismiss = { vm.dismissPanel() })"))
        val sheet = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/PanelSheet.kt").readText().replace("\r\n", "\n")
        assertTrue(sheet.contains("AppBottomSheet("))
        assertTrue(sheet.contains("R.string.chat_panel_error"))
        for (locale in listOf("values", "values-zh")) {
            val strings = repoFile("app/src/main/res/$locale/strings.xml").readText().replace("\r\n", "\n")
            for (key in listOf("chat_panel_title", "chat_panel_action", "chat_panel_prompt", "chat_panel_error", "chat_panel_needs_prompt")) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}
