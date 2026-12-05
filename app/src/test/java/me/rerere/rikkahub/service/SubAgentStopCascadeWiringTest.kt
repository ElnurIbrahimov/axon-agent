package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pin for the unified stop cascade: `ChatService.stopGeneration` must cancel the
 * conversation's sub-agents via `SubAgentRegistry.cancelAllForParent`, and the DI wiring
 * must hand the registry to `ChatService`. Before this, the cascade existed only in the
 * Telegram /stop handler — an in-app Stop left sub-agents running and spending (the
 * registry's own KDoc had claimed the in-app button was hooked; it was not).
 */
class SubAgentStopCascadeWiringTest {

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
    fun `stopGeneration cascades to the sub-agent registry`() {
        val source = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        val body = source
            .substringAfter("suspend fun stopGeneration(")
            .substringBefore("internal fun cancelledToolByUser(")
        assertTrue(
            "stopGeneration must cancel sub-agents via the registry",
            body.contains("subAgentRegistry.cancelAllForParent(conversationId.toString())"),
        )
    }

    @Test
    fun `ChatService is constructed with the sub-agent registry`() {
        val module = repoFile("app/src/main/java/me/rerere/rikkahub/di/AppModule.kt").readText().replace("\r\n", "\n")
        val construction = module.substringAfter("ChatService(").take(1500)
        assertTrue(
            "AppModule must provide the registry to ChatService",
            construction.contains("subAgentRegistry = get()"),
        )
    }
}
