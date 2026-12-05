package me.rerere.rikkahub.ui.components.message

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-10-10 program Phase 7 - "Ask the panel" is available from any message's actions. */
class AskPanelEntryWiringTest {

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

    private fun read(relative: String) = repoFile(relative).readText().replace("\r\n", "\n")

    @Test
    fun `sheet, message, list and page are wired end to end`() {
        val sheet = read("app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessageActions.kt")
        assertTrue(sheet.contains("onAskPanel: () -> Unit = {},"))
        assertTrue(sheet.contains("HugeIcons.AiBrain01"))
        assertTrue(sheet.contains("R.string.chat_panel_action"))

        val message = read("app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessage.kt")
        assertTrue(message.contains("onAskPanel: () -> Unit = {},"))
        assertTrue(message.contains("onAskPanel = onAskPanel,"))

        val list = read("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatList.kt")
        assertTrue(list.contains("onAskPanel: (UIMessage) -> Unit = {},"))
        assertTrue(list.contains("onAskPanel(node.currentMessage)"))

        val page = read("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt")
        assertTrue(page.contains("vm.preparePanel(prompt.take(4000))"))
    }
}
