package me.rerere.rikkahub.ui.pages.chat

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C18 - setWallpaper must PERSIST: the in-memory-only update reverted on the 5 s
 * session eviction (the sibling memory toggle hits the same trap and saves; this one
 * never did).
 */
class WallpaperPersistWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `setWallpaper saves the conversation after the in-memory update`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt").readText().replace("\r\n", "\n")
        val fn = vm.substringAfter("fun setWallpaper(wallpaper: String?)").substringBefore("}")
        assertTrue(
            "setWallpaper must call saveConversationAsync() so the choice survives session eviction",
            fn.contains("saveConversationAsync()"),
        )
    }
}
