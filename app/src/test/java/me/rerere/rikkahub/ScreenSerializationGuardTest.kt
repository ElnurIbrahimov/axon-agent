package me.rerere.rikkahub

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ten-lens 2026-10-11 L7-01 pin: Nav3 persists the back stack via kotlinx-serialization,
 * so EVERY Screen subtype must carry @Serializable or a restore/save containing that
 * destination throws. Screen.Entities shipped without it.
 */
class ScreenSerializationGuardTest {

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
    fun `every Screen subtype carries Serializable`() {
        val lines = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n").lines()
        val declaration = Regex("""^\s*(?:data object|data class|object|class)\s+(\w+).*:\s*Screen\b""")
        val missing = mutableListOf<String>()
        lines.forEachIndexed { index, line ->
            val match = declaration.find(line) ?: return@forEachIndexed
            val context = lines.subList((index - 4).coerceAtLeast(0), index)
                .filter { it.isNotBlank() }
                .joinToString("\n")
            if (!context.contains("@Serializable")) missing += match.groupValues[1]
        }
        assertTrue(
            "Screen subtypes missing @Serializable (ten-lens-2026-10-11 L7-01): $missing",
            missing.isEmpty(),
        )
    }
}
