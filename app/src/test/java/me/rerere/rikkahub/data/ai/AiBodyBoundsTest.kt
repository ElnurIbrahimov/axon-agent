package me.rerere.rikkahub.data.ai

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * deep-10 02-F1 - every provider-layer response read must go through HttpBodyLimit
 * (readCappedString). A raw `body.string()` re-introduces the unbounded-read OOM class.
 */
class AiBodyBoundsTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `no provider file reads a response body unbounded`() {
        val files = listOf(
            "ai/src/main/java/me/rerere/ai/provider/providers/openai/ChatCompletionsAPI.kt",
            "ai/src/main/java/me/rerere/ai/provider/providers/openai/ResponseAPI.kt",
            "ai/src/main/java/me/rerere/ai/provider/providers/openai/OpenAIProvider.kt",
            "ai/src/main/java/me/rerere/ai/provider/providers/claude/ClaudeProvider.kt",
            "ai/src/main/java/me/rerere/ai/provider/providers/google/GoogleProvider.kt",
            "ai/src/main/java/me/rerere/ai/provider/providers/google/vertex/ServiceAccountTokenProvider.kt",
            "app/src/main/java/me/rerere/rikkahub/data/codex/CodexProvider.kt",
            "app/src/main/java/me/rerere/rikkahub/data/grok/GrokProvider.kt",
            "app/src/main/java/me/rerere/rikkahub/data/codex/CodexAccountRepository.kt",
            "app/src/main/java/me/rerere/rikkahub/data/grok/GrokAccountRepository.kt",
            "app/src/main/java/me/rerere/rikkahub/data/gemini/GeminiAccountRepository.kt",
        )
        files.forEach { relative ->
            val src = repoFile(relative).readText().replace("\r\n", "\n")
            val raw = Regex(""".body\??.string\(\)""").findAll(src).count()
            assertTrue("$relative still reads a body unbounded ($raw sites)", raw == 0)
            assertTrue("$relative must use the capped reader", src.contains("readCappedString("))
        }
    }

    @Test
    fun `the shared stream transport reads error bodies bounded`() {
        // Every provider stream maps its failures here, so its error-body read must stay capped.
        val relative = "ai/src/main/java/me/rerere/ai/provider/stream/SseChunkFlow.kt"
        val src = repoFile(relative).readText().replace("\r\n", "\n")
        val raw = Regex(""".body\??.string\(\)""").findAll(src).count()
        assertTrue("$relative reads a body unbounded ($raw sites)", raw == 0)
        assertTrue("$relative must use the capped reader", src.contains("HttpBodyLimit.readCappedStringOrEmpty("))
    }

    @Test
    fun `deep-10 02 parity branches are present`() {
        val claude = repoFile("ai/src/main/java/me/rerere/ai/provider/providers/claude/ClaudeProvider.kt").readText().replace("\r\n", "\n")
        assertTrue(claude.contains("shouldRetryClaudeMaxTokens"))
        assertTrue(claude.contains("CLAUDE_RETRY_MAX_TOKENS"))

        val responses = repoFile("ai/src/main/java/me/rerere/ai/provider/providers/openai/ResponseAPI.kt").readText().replace("\r\n", "\n")
        assertTrue(responses.contains("\"refusal\" ->"))
        assertTrue(responses.contains("\"image_generation_call\" ->"))

        val interceptor = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/RequestLoggingInterceptor.kt").readText().replace("\r\n", "\n")
        assertTrue(interceptor.contains("redactUrlForLog"))
        assertTrue(interceptor.contains("REQUEST_LOG_BODY_CAPTURE_BYTES"))
    }
}
