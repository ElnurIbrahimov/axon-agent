package me.rerere.rikkahub.data.codex

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the Codex non-streaming path: the backend rejects stream=false ("Stream must be
 * set to true"), so generateText must collect the stream internally. Regression for the
 * Ask-the-Panel failures on GPT-5.6-* models.
 */
class CodexGenerateTextStreamingTest {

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
    fun `generateText collects the streamed response`() {
        val src = repoFile("app/src/main/java/me/rerere/rikkahub/data/codex/CodexProvider.kt").readText().replace("\r\n", "\n")
        assertTrue("uses the chunk handler", src.contains("StreamChunkHandler(params.model)"))
        assertTrue("streams internally", src.contains("stream = true"))
        // the old broken shape must be gone
        assertTrue("no stream=false in generateText", !src.contains("withCodexParams(params, account, stream = false)"))
    }
}
