package me.rerere.rikkahub.platform

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.1.3 - :web must own a distinct package.
 *
 * The library module and `:app`'s web API code both lived in `me.rerere.rikkahub.web`, so
 * `import me.rerere.rikkahub.web.X` was ambiguous by module and the boundary was invisible
 * in source. :web is now `me.rerere.rikkahub.webserver`; app-side route code keeps
 * `...rikkahub.web`. This test pins the distinction.
 */
class WebModulePackageTest {

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return dir
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `the web library declares its own package`() {
        val entry = File(
            repoRoot(),
            "web/src/main/java/me/rerere/rikkahub/webserver/Entry.kt",
        )
        assertTrue("runner entry lives under the webserver package dir", entry.isFile)
        assertTrue(
            "entry declares the webserver package",
            entry.readText().replace("\r\n", "\n").lineSequence().any { it.trim() == "package me.rerere.rikkahub.webserver" },
        )
        assertTrue("startWebServer is still the public entry", entry.readText().replace("\r\n", "\n").contains("fun startWebServer("))
    }

    @Test
    fun `no kotlin source in the web library reuses the app web package`() {
        val offenders = File(repoRoot(), "web/src")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file ->
                file.useLines { lines -> lines.any { it.trim() == "package me.rerere.rikkahub.web" } }
            }
            .map { it.relativeTo(repoRoot()).path }
            .toList()
        assertFalse("web-library files still declare the colliding app package: $offenders", offenders.isNotEmpty())
    }

    @Test
    fun `app code imports the web library through its new package`() {
        val manager = File(
            repoRoot(),
            "app/src/main/java/me/rerere/rikkahub/web/WebServerManager.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue(
            "the app imports the library's own package",
            manager.contains("import me.rerere.rikkahub.webserver.startWebServer"),
        )
        assertFalse(
            "the ambiguous same-package import is gone",
            manager.contains("import me.rerere.rikkahub.web.startWebServer"),
        )
    }
}
