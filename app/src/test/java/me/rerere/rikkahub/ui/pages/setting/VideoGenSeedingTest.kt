package me.rerere.rikkahub.ui.pages.setting

import java.io.File
import me.rerere.rikkahub.videogen.VideoGenConfig
import me.rerere.rikkahub.videogen.VideoGenProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 08-P2 - the settings page must seed its key/model fields from the first REAL
 * config (not the empty default) and re-seed only when the provider changes.
 */
class VideoGenSeedingTest {

    @Test
    fun `first real config seeds the provider's stored key and model`() {
        val cfg = VideoGenConfig(
            provider = VideoGenProvider.MINIMAX,
            apiKeys = mapOf(VideoGenProvider.MINIMAX to "sk-live"),
            models = mapOf(VideoGenProvider.MINIMAX to "video-01"),
        )
        assertEquals("sk-live" to "video-01", videoGenSeedFor(null, cfg))
    }

    @Test
    fun `the same provider never re-seeds over edits`() {
        val cfg = VideoGenConfig(provider = VideoGenProvider.ALIYUN)
        assertNull(videoGenSeedFor(VideoGenProvider.ALIYUN, cfg))
    }

    @Test
    fun `switching provider re-seeds from that provider's stored values`() {
        val cfg = VideoGenConfig(
            provider = VideoGenProvider.VOLCENGINE,
            apiKeys = mapOf(VideoGenProvider.VOLCENGINE to "vk"),
        )
        assertEquals("vk" to "", videoGenSeedFor(VideoGenProvider.MINIMAX, cfg))
    }

    @Test
    fun `the page waits for a real emission before seeding`() {
        val src = File("src/main/java/me/rerere/rikkahub/ui/pages/setting/SettingVideoGenPage.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("collectAsStateWithLifecycle(initialValue = null)"))
        assertTrue(src.contains("videoGenSeedFor(seededProvider, real)"))
    }
}
