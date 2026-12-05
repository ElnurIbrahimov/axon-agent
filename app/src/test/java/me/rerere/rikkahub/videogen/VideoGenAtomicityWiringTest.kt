package me.rerere.rikkahub.videogen

import java.io.File
import java.util.concurrent.TimeUnit
import me.rerere.rikkahub.data.ai.net.withEgressGuard
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C20 - media-surface wiring pins: the ImgGen gallery must not list video rows as
 * dead tiles, the video success finalize must be self-healing/idempotent, generate_video
 * must carry the conversation id, and the developer log list must render entries.
 */
class VideoGenAtomicityWiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `video success finalize is self-healing and idempotent`() {
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/videogen/VideoGenRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("mediaExistsByPath(mediaPath)"))
        assertTrue(repo.contains("val existingFile = row.localPath?.let { File(it) }?.takeIf { it.isFile }"))
        val dao = repoFile("app/src/main/java/me/rerere/rikkahub/data/db/dao/GenMediaDAO.kt").readText().replace("\r\n", "\n")
        assertTrue(dao.contains("EXISTS(SELECT 1 FROM genmediaentity WHERE path = :path)"))
    }

    @Test
    fun `the video download gets a video-sized call limit`() {
        // The guard's default 30 s cut a large video off mid-download; the limit must stay under
        // WorkManager's 10-minute ceiling for the poll worker that runs it.
        val limit = VideoGenRepository.VIDEO_DOWNLOAD_CALL_TIMEOUT_MS
        assertTrue(limit in 60_000L until 10 * 60_000L)
        val shared = OkHttpClient.Builder().callTimeout(15, TimeUnit.MINUTES).build()
        assertEquals(limit.toInt(), shared.withEgressGuard(callTimeoutMs = limit).callTimeoutMillis)
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/videogen/VideoGenRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("okHttpClient.withEgressGuard(callTimeoutMs = VIDEO_DOWNLOAD_CALL_TIMEOUT_MS)"))
    }

    @Test
    fun `generate_video passes the conversation id`() {
        val tool = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/GenerateVideoTool.kt").readText().replace("\r\n", "\n")
        assertTrue(tool.contains("conversationId = callerConversationId,"))
    }

    @Test
    fun `img gen gallery excludes video rows`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/imggen/ImgGenVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("entity.type != GenMediaEntity.TYPE_VIDEO_GENERATION"))
    }

    @Test
    fun `developer log list renders entries instead of empty cards`() {
        val dp = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/developer/DeveloperPage.kt").readText().replace("\r\n", "\n")
        // Audit 2026-10-18 P0.4 - the card renders the redacted summary, never the raw
        // request (log.toString() on the old data class carried the provider API key).
        assertTrue(dp.contains("log.summaryText()"))
        assertFalse(dp.contains("log.toString().take"))
    }
}
