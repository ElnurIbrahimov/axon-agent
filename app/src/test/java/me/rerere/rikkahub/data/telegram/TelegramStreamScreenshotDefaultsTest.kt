package me.rerere.rikkahub.data.telegram

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 7.1 (D5) - screenshot streaming is opt-in: the fresh-install default must read
 * OFF, and the prefs decode must keep a stored `true` working for installs that opted in
 * before the flip.
 */
class TelegramStreamScreenshotDefaultsTest {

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

    @Test
    fun `config default is off`() {
        assertFalse(TelegramBotConfig().streamScreenshots)
    }

    @Test
    fun `prefs decode treats absent as off and a stored true as on`() {
        val src = repoFile(
            "app/src/main/java/me/rerere/rikkahub/data/telegram/TelegramBotPreferences.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "prefs decode must default OFF for an absent key while honoring a stored true",
            src.contains("streamScreenshots = p[K_STREAM_SCREENSHOTS] == true"),
        )
        assertFalse(
            "the old != false (absent -> ON) decode must be gone",
            src.contains("streamScreenshots = p[K_STREAM_SCREENSHOTS] != false"),
        )
    }

    @Test
    fun `read-failure fallbacks never re-enable streaming`() {
        listOf(
            "app/src/main/java/me/rerere/rikkahub/service/TelegramCommandHandlers.kt",
            "app/src/main/java/me/rerere/rikkahub/data/telegram/TelegramInteractiveToolStreamer.kt",
            "app/src/main/java/me/rerere/rikkahub/data/telegram/TelegramBrowserScreenshotStreamer.kt",
        ).forEach { rel ->
            val src = repoFile(rel).readText().replace("\r\n", "\n")
            assertTrue("$rel must fall back to OFF on prefs read failure", src.contains("getOrDefault(false)"))
            assertFalse("$rel must not fall back to ON", src.contains("streamScreenshots }.getOrDefault(true)"))
        }
    }

    @Test
    fun `keyguard up never streams a screenshot`() {
        // Ten-lens 2026-10-11 L9-F3 - a capture taken on the lock screen can contain the
        // last foreground window; the Telegram path must refuse like the other two.
        val src = repoFile(
            "app/src/main/java/me/rerere/rikkahub/data/telegram/TelegramInteractiveToolStreamer.kt"
        ).readText().replace("\r\n", "\n")
        assertTrue(src.contains("it.isKeyguardLocked || it.isDeviceLocked"))
        assertTrue(src.contains("keyguard is up; not streaming"))
    }
}
