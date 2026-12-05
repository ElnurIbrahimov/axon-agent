package me.rerere.search

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Ten-lens 2026-10-11 L3-F1 pins: malformed provider JSON must degrade to a retryable
 * failure so the fallback chain can move on, and every engine body decode must go through
 * the single [decodeOrRetryable] entry point (a raw decodeFromString anywhere in the
 * engines re-introduces the fatal-stop bug).
 */
class SearchDecodeRetryableTest {

    @Serializable
    private data class Payload(val title: String)

    private val json = Json { ignoreUnknownKeys = true }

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
    fun `decodes a valid body`() {
        val payload = json.decodeOrRetryable<Payload>("""{"title":"ok"}""")
        assertEquals("ok", payload.title)
    }

    @Test
    fun `malformed json degrades to a retryable failure`() {
        try {
            json.decodeOrRetryable<Payload>("<html>challenge page</html>")
            fail("expected SearchRetryableException")
        } catch (expected: SearchRetryableException) {
            // The fallback chain may now try the next provider instead of stopping.
        }
    }

    @Test
    fun `engine bodies parse JSON only through the retryable helper`() {
        // deep-10 C18 - the decodeFromString pin below could not see Firecrawl's
        // parseToJsonElement + decodeFromJsonElement path, which re-introduced the
        // chain-kill for a drifting/challenge 200.
        val root = repoFile("search/src/main/java/me/rerere/search")
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "SearchFailures.kt" }
            .filter { it.readText().replace("\r\n", "\n").contains("json.parseToJsonElement(") }
            .map { it.name }
            .sorted()
            .toList()
        assertTrue("bare parseToJsonElement outside the helper: $offenders", offenders.isEmpty())
    }

    @Test
    fun `engine bodies decode only through the retryable helper`() {
        val root = repoFile("search/src/main/java/me/rerere/search")
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "SearchFailures.kt" }
            .filter { it.readText().replace("\r\n", "\n").contains("decodeFromString") }
            .map { it.name }
            .sorted()
            .toList()
        assertTrue(
            "raw decodeFromString outside the helper kills the fallback chain " +
                "(ten-lens-2026-10-11 L3-F1): $offenders",
            offenders.isEmpty(),
        )
    }

    @Test
    fun `engine bodies decode elements only through the retryable helper`() {
        // deep-20 C24 (L13) - Firecrawl's raw decodeFromJsonElement path bypassed the
        // string helper: its SerializationException still killed the fallback chain.
        // The OrRetryable call form is allowed; raw element decodes are not.
        val root = repoFile("search/src/main/java/me/rerere/search")
        val rawCall = Regex("decodeFromJsonElement[<(]")
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "SearchFailures.kt" }
            .filter { file -> rawCall.containsMatchIn(file.readText().replace("\r\n", "\n")) }
            .map { it.name }
            .sorted()
            .toList()
        assertTrue("raw decodeFromJsonElement outside the helper: $offenders", offenders.isEmpty())
    }

    @Test
    fun `element decode degrades to a retryable failure`() {
        val element = Json.parseToJsonElement("""{"title":123}""")
        try {
            json.decodeFromJsonElementOrRetryable<Payload>(element)
            fail("expected SearchRetryableException")
        } catch (expected: SearchRetryableException) {
            // The fallback chain may now try the next provider instead of stopping.
        }
    }
}
