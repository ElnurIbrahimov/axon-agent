package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.utils.escapeLikeWildcards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * dig 07 F-10 - SMS and Calendar LIKE queries ran user text through `%...%` unescaped, so a
 * query containing % or _ matched as a wildcard (counter-intuitive results / accidental
 * full scans). These pin the escape fn itself and the two call sites' pairing with the
 * ESCAPE clause.
 */
class LocalToolLikeEscapeTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from " + System.getProperty("user.dir"))
    }

    private fun read(path: String) = repoFile(path).readText().replace("\r\n", "\n")

    @Test
    fun `escapes like metacharacters`() {
        assertEquals("50\\%", escapeLikeWildcards("50%"))
        assertEquals("a\\_b", escapeLikeWildcards("a_b"))
        assertEquals("back\\\\slash", escapeLikeWildcards("back\\slash"))
        assertEquals("plain", escapeLikeWildcards("plain"))
    }

    @Test
    fun `sms inbox tool escapes its body query`() {
        val sms = read("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/SmsInboxTool.kt")
        assertTrue(sms.contains("body LIKE ? ESCAPE"))
        assertTrue(sms.contains("escapeLikeWildcards(query)"))
    }

    @Test
    fun `calendar tool escapes its title query`() {
        val cal = read("app/src/main/java/me/rerere/rikkahub/data/ai/tools/local/CalendarTool.kt")
        assertTrue(cal.contains("TITLE} LIKE ? ESCAPE"))
        assertTrue(cal.contains("escapeLikeWildcards(query)"))
    }
}
