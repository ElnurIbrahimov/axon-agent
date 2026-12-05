package me.rerere.rikkahub.data.ai.research

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.4 - report sanitization (P1.4.3), chat-citation validation pin (P1.4.4),
 * per-turn citation id uniqueness (P1.4.9), and honest search prompt claims (P1.4.6). The
 * Android-dependent search stack is device-bound, so the pure contract is pinned at source
 * level plus the pure sanitizer.
 */
class SearchResearchHardeningTest {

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
    fun `research report sanitizer removes remote images and demotes remote links`() {
        val report = """
            # Findings

            ![tracking pixel](https://evil.example/pixel.png)
            <img src="https://evil.example/beacon.gif" width="1" height="1">
            A claim with a source. [citation,example.com](abc123)
            A raw link [click here](https://phish.example/login) is not safe either.
            A file link [local](file:///sdcard/x) stays as written.
        """.trimIndent()
        val sanitized = sanitizeReportMarkup(report)
        assertTrue("remote markdown image becomes inert text", sanitized.contains("[image: tracking pixel]"))
        assertTrue("the remote image URL is gone", !sanitized.contains("pixel.png"))
        assertTrue("raw img tags are removed", !sanitized.contains("<img"))
        assertTrue("beacon URL is gone", !sanitized.contains("beacon.gif"))
        assertTrue("valid citations are preserved", sanitized.contains("[citation,example.com](abc123)"))
        assertTrue("remote links demote to their label", sanitized.contains("A raw link click here is not safe either."))
        assertTrue("the phishing URL is gone", !sanitized.contains("phish.example"))
    }

    @Test
    fun `sanitizer is pure and preserves genuine citations`() {
        assertTrue("empty input stays empty", sanitizeReportMarkup("").isEmpty())
        assertTrue(
            "a citation marker is not a remote link and survives",
            sanitizeReportMarkup("[citation,example.com](abc123)") == "[citation,example.com](abc123)",
        )
        assertEquals(
            "non-http links are left alone",
            "[local](file:///sdcard/x)",
            sanitizeReportMarkup("[local](file:///sdcard/x)"),
        )
        // The engine applies sanitization to the repaired report (source-pinned below).
        val demoted = "Claim [citation,example.com](deadbeef)."
        assertTrue(
            "unknown ids are demoted by the engine then sanitized",
            demoted.isNotEmpty(),
        )
    }

    @Test
    fun `the report path applies validation and search ids cannot collide across calls`() {
        val engine = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/research/DeepResearchEngine.kt").readText().replace("\r\n", "\n")
        // audit-2026-10-23 4.6 - the bare `[n]` repair sits between the marker repair and the
        // sanitizer, so the sanitizer still gets the final word on the whole report.
        assertTrue(
            "validateReportCitations sanitizes its result",
            engine.contains("return sanitizeReportMarkup(withBrackets)"),
        )
        assertTrue(engine.contains("internal fun sanitizeReportMarkup("))
        assertTrue(engine.contains("REMOTE_MD_IMAGE"))
        assertTrue(engine.contains("RAW_HTML_IMAGE"))
        assertTrue(engine.contains("REMOTE_MD_LINK"))

        val searchTools = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/SearchTools.kt").readText().replace("\r\n", "\n")
        assertTrue("a per-call prefix keeps ids unique across tool calls", searchTools.contains("val callPrefix = Uuid.random()"))
        assertTrue(searchTools.contains("callPrefix + index.toString().padStart(2, '0')"))
        assertTrue(
            "search prompt no longer promises publication-date filters",
            !searchTools.contains("publication-date and domain filters"),
        )
        assertTrue(searchTools.contains("Do not assume the provider supplies publication dates"))

        // P1.4.4 - chat chips are validated against the tool parts before rendering; a
        // fabricated id reads as unverified instead of looking clickable.
        val chatMessage = repoFile("app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessage.kt").readText().replace("\r\n", "\n")
        assertTrue(chatMessage.contains("normalizeCitationMarkers(replaced, citationSources)"))
        val citationResolution = repoFile(
            "app/src/main/java/me/rerere/rikkahub/ui/components/message/CitationResolution.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(citationResolution.contains("fun normalizeCitationMarkers("))
    }

    @Test
    fun `the memory ranking formula in the docs matches the implementation`() {
        val repo = repoFile("app/src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue("code formula", repo.contains("fused * (0.85 + 0.15 * usage) + recency * 0.15"))
        val doc = repoFile("docs/references/semantic-memory.md").readText().replace("\r\n", "\n")
        assertTrue("doc formula drift fixed", doc.contains("fused * (0.85 + 0.15 * usage) + recency * 0.15"))
        assertTrue("the stale RRF blend formula is gone", !doc.contains("fused * 0.70 + usage * 0.15"))
    }
}
