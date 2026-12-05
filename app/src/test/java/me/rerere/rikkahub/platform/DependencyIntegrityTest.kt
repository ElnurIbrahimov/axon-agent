package me.rerere.rikkahub.platform

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.1.2 - dependency integrity.
 *
 * `:common` used to expose okhttp / QuickJS / FloatingX / commons-text / kotlinx-datetime
 * via `api()`, so every consumer compiled against transitive libraries it never declared
 * (and a future removal would break modules at a distance). These libraries are :common
 * implementation details now; a module that imports them must declare them directly.
 * This test is the direction gate: it scrapes each module's Kotlin sources, maps the import
 * prefixes to catalog libraries, and requires the matching declaration in that module's own
 * build file.
 */
class DependencyIntegrityTest {

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    /** import prefix -> catalog accessor that must appear in the module's build file. */
    private val leaked = mapOf(
        "package okhttp3" to "libs.okhttp",
        "import okhttp3." to "libs.okhttp",
        "import com.whl.quickjs" to "libs.quickjs",
        "import com.petterp" to "libs.floatingx",
        "import org.apache.commons.text" to "libs.commons.text",
        "import kotlinx.datetime" to "libs.kotlinx.datetime",
    )

    @Test
    fun `common does not leak implementation details via api`() {
        val common = File(repoRoot(), "common/build.gradle.kts").readText().replace("\r\n", "\n")
        listOf(
            "api(libs.okhttp)",
            "api(libs.okhttp.sse)",
            "api(libs.okhttp.logging)",
            "api(libs.quickjs)",
            "api(libs.floatingx)",
            "api(libs.floatingx.compose)",
            "api(libs.commons.text)",
            "api(libs.kotlinx.datetime)",
        ).forEach { leakedDecl ->
            assertFalse(":common must not expose $leakedDecl", common.contains(leakedDecl))
        }
        // The libraries are still consumed by :common itself - implementation keeps them.
        assertTrue(common.contains("implementation(libs.okhttp)"))
        assertTrue(common.contains("implementation(libs.quickjs)"))
        assertTrue(common.contains("implementation(libs.kotlinx.datetime)"))
    }

    @Test
    fun `modules declare the leaked libraries they import`() {
        val modules = listOf(
            "app", "ai", "search", "speech", "videogen", "oauth", "local-llm", "common",
        )
        val problems = mutableListOf<String>()
        for (module in modules) {
            val dir = File(repoRoot(), "$module/src")
            if (!dir.isDirectory) continue
            val imports = dir.walkTopDown()
                .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
                .flatMap { file -> file.useLines { lines -> lines.filter { it.startsWith("import ") }.toList().asSequence() } }
                .toSet()
            val buildText = File(repoRoot(), "$module/build.gradle.kts").takeIf { it.isFile }?.readText()?.replace("\r\n", "\n") ?: ""
            for ((prefix, accessor) in leaked) {
                val uses = if (prefix == "package okhttp3") false else imports.any { it.contains(prefix.removePrefix("import ")) }
                if (uses && !buildText.contains(accessor)) {
                    problems += "$module imports $prefix but does not declare $accessor"
                }
            }
        }
        assertTrue(
            "undeclared transitive dependencies (declare them directly instead of relying on :common api()):\n" +
                problems.joinToString("\n"),
            problems.isEmpty(),
        )
    }
}
