package me.rerere.rikkahub.platform

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.5 - governance docs + comment-marker budget.
 *
 * Round markers are archaeology, not documentation: they accumulate and go stale. The counts
 * below are the recorded baseline (main sources, all modules). A change that needs a marker
 * pattern increase must update the baseline in the same reviewed commit; ordinary changes
 * must not grow it.
 */
class CommentMarkerBudgetTest {

    private val moduleDirs = listOf(
        "app", "ai", "common", "search", "web", "local-llm", "oauth", "speech",
        "videogen", "workspace", "document", "highlight", "material3", "llama-cpp", "benchmark",
    )

    /**
     * audit-2026-10-23 6.4 - the patterns are case-INSENSITIVE.
     *
     * They used to be `deep-\d+` and `Ten-lens`, which happened to match the historical spellings
     * and completely missed the lowercase `ten-lens` that newer commits use: 105 occurrences were
     * invisible to the gate. A ratchet that cannot see the dominant form is not a ratchet.
     *
     * [baselines] are the MEASURED counts under the corrected patterns, so the ten-lens number
     * rises from 349 to 454 - that is coverage being restored, not a limit being relaxed: the
     * sites always existed, the gate just stopped counting them.
     */
    internal companion object {
        internal val MARKER_PATTERNS: Map<String, Regex> = mapOf(
            "deep-round" to Regex("deep-\\d+", RegexOption.IGNORE_CASE),
            "ten-lens" to Regex("ten-lens", RegexOption.IGNORE_CASE),
            "sota-round" to Regex("SOTA-\\d", RegexOption.IGNORE_CASE),
            "improve-round" to Regex("improve-\\d+", RegexOption.IGNORE_CASE),
            "audit-date" to Regex("audit[-/ ]20\\d\\d-\\d\\d-\\d\\d", RegexOption.IGNORE_CASE),
            "dig-round" to Regex("\\bdig \\d+\\b", RegexOption.IGNORE_CASE),
        )

        /**
         * Measured 2026-11-09 over all module `src/main` sources, after the tags were stripped
         * from the comments. Only ratchets down. The one `deep-round` left is an SQL comment
         * inside the FTS query string (MessageFtsManager), which is code, not a Kotlin comment.
         */
        internal val MARKER_BASELINES: Map<String, Int> = mapOf(
            "deep-round" to 1,
            "ten-lens" to 0,
            "sota-round" to 0,
            "improve-round" to 0,
            "audit-date" to 0,
            "dig-round" to 0,
        )
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun mainSources(): List<File> = moduleDirs.flatMap { module ->
        val src = File(repoRoot(), "$module/src/main")
        if (!src.isDirectory) emptyList()
        else src.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "kts") }.toList()
    }

    @Test
    fun `comment markers stay at or below the recorded baseline`() {
        val sources = mainSources()
        assertTrue("source scan found files", sources.isNotEmpty())
        val texts = sources.map { it.readText().replace("\r\n", "\n") }
        MARKER_PATTERNS.forEach { (name, regex) ->
            val baseline = MARKER_BASELINES.getValue(name)
            val count = texts.sumOf { regex.findAll(it).count() }
            assertTrue(
                "marker '$name' grew to $count (baseline $baseline); link to the doc/issue " +
                    "instead of adding a round marker, or bump the baseline deliberately",
                count <= baseline,
            )
        }
    }

    @Test
    fun `the marker patterns catch every spelling in use`() {
        // The regression this pins: a case-sensitive pattern certified "no growth" while a newer
        // spelling of the same marker went uncounted.
        val fixture = """
            // deep-10 C22 and Deep-07 legacy
            // Ten-lens 2026-10-11 L1-05
            // ten-lens 2026-10-22 L07-P8
            // TEN-LENS uppercase
            // SOTA-6 and sota-6
        """.trimIndent()

        assertEquals(
            "every casing of a round marker must be counted",
            // 2 deep (one lowercase, one capitalised) + 3 ten-lens + 2 sota = 7
            7,
            MARKER_PATTERNS.getValue("ten-lens").findAll(fixture).count() +
                MARKER_PATTERNS.getValue("deep-round").findAll(fixture).count() +
                MARKER_PATTERNS.getValue("sota-round").findAll(fixture).count(),
        )
    }

    @Test
    fun `the baseline map covers every pattern`() {
        assertEquals(MARKER_PATTERNS.keys, MARKER_BASELINES.keys)
    }

    @Test
    fun `the governance docs exist and are linked from the README`() {
        val root = repoRoot()
        listOf(
            "SECURITY.md",
            "CONTRIBUTING.md",
            // AGENTS.md is deliberately local-only: .gitignore excludes agent workspace
            // files from the public fork, so only the tracked docs are required here.
            "docs/references/threat-model.md",
            "docs/references/distribution-and-permissions.md",
            "docs/references/tool-surface.md",
        ).forEach { relative ->
            assertTrue("missing governance doc: $relative", File(root, relative).isFile)
        }
        val readme = File(root, "README.md").readText().replace("\r\n", "\n")
        listOf("SECURITY.md", "docs/references/threat-model.md", "CONTRIBUTING.md").forEach { link ->
            assertTrue("README does not link $link", readme.contains(link))
        }
        val contributing = File(root, "CONTRIBUTING.md").readText().replace("\r\n", "\n")
        assertTrue(
            "feature-budget rule documented",
            contributing.contains("policy class") && contributing.contains("doc line"),
        )
        assertTrue(
            "marker policy documented",
            contributing.contains("CommentMarkerBudget") || contributing.contains("Comment markers"),
        )
        val security = File(root, "SECURITY.md").readText().replace("\r\n", "\n")
        assertTrue("private reporting path documented", security.contains("security advisory"))
        assertTrue("threat model linked", security.contains("threat-model.md"))
    }
}
