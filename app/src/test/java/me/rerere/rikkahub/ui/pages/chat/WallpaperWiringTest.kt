package me.rerere.rikkahub.ui.pages.chat

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 4.3 remainder - per-chat wallpaper wiring: schema v45, mappers, VM setter, renderer
 * call site, dialog entry and locales.
 */
class WallpaperWiringTest {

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
    fun `schema v45 adds the wallpaper column`() {
        val entity = read("app/src/main/java/me/rerere/rikkahub/data/db/entity/ConversationEntity.kt")
        assertTrue(entity.contains("@ColumnInfo(\"wallpaper\", defaultValue = \"\")"))
        // Current-version pins live in the newest schema test (CommitmentNudgeSchema46Test);
        // this file keeps the entity + hop pins only.
        val factory = read("app/src/main/java/me/rerere/rikkahub/data/db/AppDatabaseFactory.kt")
        assertTrue(factory.contains("Migration_44_45"))
        val migration = read("app/src/main/java/me/rerere/rikkahub/data/db/migrations/Migration_44_45.kt")
        assertTrue(migration.contains("ALTER TABLE `ConversationEntity` ADD COLUMN `wallpaper` TEXT NOT NULL DEFAULT ''"))
    }

    @Test
    fun `domain and mappers round-trip the wallpaper`() {
        val model = read("app/src/main/java/me/rerere/rikkahub/data/model/Conversation.kt")
        assertTrue(model.contains("val wallpaper: String? = null,"))
        val repo = read("app/src/main/java/me/rerere/rikkahub/data/repository/ConversationRepository.kt")
        assertTrue(repo.contains("wallpaper = conversation.wallpaper ?: \"\","))
        assertTrue(repo.contains("wallpaper = conversationEntity.wallpaper.ifEmpty { null },"))
    }

    @Test
    fun `chat renders the override and offers the dialog`() {
        val vm = read("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt")
        assertTrue(vm.contains("fun setWallpaper(wallpaper: String?)"))
        val page = read("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt")
        assertTrue(page.contains("conversationWallpaper = conversation.wallpaper,"))
        assertTrue(page.contains("WallpaperDialog("))
        // The entry lives in the chat options sheet (tap the chat title); that the sheet's
        // Wallpaper row reaches the callback is ChatOptionsContentTest's behaviour test.
        assertTrue(page.contains("onOpenWallpaper = { showWallpaperDialog = true }"))
        for (locale in listOf("values", "values-zh")) {
            val strings = read("app/src/main/res/$locale/strings.xml")
            for (key in listOf("chat_wallpaper_title", "chat_wallpaper_default", "chat_wallpaper_gradient", "chat_wallpaper_none", "chat_wallpaper_action")) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}
