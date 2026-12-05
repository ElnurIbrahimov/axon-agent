package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA plan 4.3 - fork provenance: every fork title carries the prefix + source, the
 * header badge predicate matches exactly those titles, and the wiring stays connected.
 */
class ForkTitleProvenanceTest {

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
    fun `fork titles carry the prefix and the source`() {
        assertEquals("Fork \u00b7 Tides", defaultForkTitle("Tides"))
        assertEquals("Fork \u00b7 untitled", defaultForkTitle("   "))
        assertEquals(120, defaultForkTitle("x".repeat(500)).length)
    }

    @Test
    fun `predicate matches only fork titles`() {
        assertTrue(isForkTitle(defaultForkTitle("Tides")))
        assertFalse(isForkTitle("Tides"))
        assertFalse(isForkTitle(""))
    }

    @Test
    fun `fork creation and header badge are wired`() {
        val service = repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatSupportFunctions.kt").readText().replace("\r\n", "\n") + 
            repoFile("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(service.contains("title = defaultForkTitle(source.title),"))
        assertTrue(service.contains("internal fun defaultForkTitle("))
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("isForkTitle(conversation.title)"))
        for (locale in listOf("values", "values-zh")) {
            val strings = repoFile("app/src/main/res/$locale/strings.xml").readText().replace("\r\n", "\n")
            assertTrue("$locale missing badge", strings.contains("name=\"chat_forked_badge\""))
        }
    }
}
