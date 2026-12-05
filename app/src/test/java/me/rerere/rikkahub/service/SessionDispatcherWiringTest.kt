package me.rerere.rikkahub.service

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * dig 10 F-6 - sessions and the queue-dispatch hop must not inherit Dispatchers.Main.
 * The broader F-5 inventory (launchGenerationJob / sendQueuedMessage started on Main) is
 * explicitly staged for its own round; these pins keep the landed half from regressing.
 */
class SessionDispatcherWiringTest {

    private fun read(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative).readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `conversation sessions run on a default-dispatcher scope`() {
        val service = read("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt")
        assertTrue(service.contains("CoroutineScope(appScope.coroutineContext + Dispatchers.Default)"))
        assertTrue(service.contains("appScope.launch(Dispatchers.Default) { dispatchNextQueuedMessage(id) }"))
        // The plain-Main form must not linger.
        org.junit.Assert.assertFalse(service.contains("scope = appScope,\n"))
    }
}
