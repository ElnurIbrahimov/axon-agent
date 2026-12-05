package me.rerere.rikkahub.launcher

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M34 - QS tile pack + dynamic recent-chat shortcuts. */
class LauncherSurfacesTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `tile pack is declared and wired to real actions`() {
        val manifest = repoFile("app/src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        for (tile in listOf(
            "VoiceTileService", "NewChatTileService", "ClipboardTileService",
            "ScreenContextTileService", "StopAgentTileService",
        )) {
            assertTrue("missing $tile", manifest.contains("android:name=\".service.$tile\""))
        }
        val newChat = repoFile("app/src/main/java/me/rerere/rikkahub/service/NewChatTileService.kt").readText().replace("\r\n", "\n")
        assertTrue(newChat.contains("me.rerere.rikkahub.ACTION_NEW_CHAT"))
        assertTrue(newChat.contains("unlockAndRun"))
        val stop = repoFile("app/src/main/java/me/rerere/rikkahub/service/StopAgentTileService.kt").readText().replace("\r\n", "\n")
        assertTrue(stop.contains("generatingConversationIds()"))
        assertTrue(stop.contains("Tile.STATE_ACTIVE"))
        assertTrue(stop.contains("chatService.stopGeneration(id)"))
    }

    @Test
    fun `widget v2 shows state and the recent chat`() {
        // improve-10 M35
        val layout = repoFile("app/src/main/res/layout/quick_ask_widget.xml").readText().replace("\r\n", "\n")
        assertTrue(layout.contains("@+id/widget_status"))
        assertTrue(layout.contains("@+id/widget_recent"))
        val provider = repoFile("app/src/main/java/me/rerere/rikkahub/widget/QuickAskWidgetProvider.kt").readText().replace("\r\n", "\n")
        assertTrue(provider.contains("widgetSnapshot"))
        assertTrue(provider.contains("notifyStateChanged"))
        assertTrue(provider.contains("generatingConversationIds()"))
        val controller = repoFile("app/src/main/java/me/rerere/rikkahub/service/chat/ChatNotificationController.kt").readText().replace("\r\n", "\n")
        assertTrue(controller.contains("QuickAskWidgetProvider.notifyStateChanged"))
        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("QuickAskWidgetProvider.notifyStateChanged"))
    }

    @Test
    fun `recent chats ride dynamic shortcuts`() {
        val app = repoFile("app/src/main/java/me/rerere/rikkahub/AxonApp.kt").readText().replace("\r\n", "\n")
        assertTrue(app.contains("refreshChatShortcuts()"))
        assertTrue(app.contains("setDynamicShortcuts"))
        assertTrue(app.contains("getRecentConversations(settings.assistantId, limit = 4)"))
        assertTrue(app.contains("putExtra(\"conversationId\", conversation.id.toString())"))

        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("fun generatingConversationIds(): Set<Uuid>"))
    }
}
