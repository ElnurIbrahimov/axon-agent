package me.rerere.rikkahub.platform

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.2 - build integrity pins: signing comes from env with a documented
 * fail-fast, configuration-cache hazards stay out of the build scripts, the APK/artifact
 * matrix is explicit, and the R8 keep rules / baseline profile stay documented.
 */
class BuildConfigIntegrityTest {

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
    fun `release signing is env-first with a documented hard fail`() {
        val app = repoFile("app/build.gradle.kts").readText().replace("\r\n", "\n")
        listOf(
            "RIKKAHUB_KEYSTORE",
            "RIKKAHUB_KEYSTORE_PASSWORD",
            "RIKKAHUB_KEY_ALIAS",
            "RIKKAHUB_KEY_PASSWORD",
        ).forEach { assertTrue("missing $it support", app.contains(it)) }
        assertTrue("incomplete env is a hard error", app.contains("set all of RIKKAHUB_KEYSTORE"))
        // S12: the switch the build reads is the one tools/release.sh turns on.
        val signingSwitch = Regex("""gradleProperty\("(rikkahub\.requireReleaseSigning)"\)""").find(app)?.groupValues?.get(1)
        assertTrue("the build reads a fail-fast switch", signingSwitch != null)
        val release = repoFile("tools/release.sh").readText().replace("\r\n", "\n")
        // On the build command itself: the comment above it names the switch too.
        val buildsWithSwitch = release.lines().any { line -> line.trimStart().startsWith("./gradlew ") && "-P$signingSwitch=true" in line }
        assertTrue("tools/release.sh builds with -P$signingSwitch=true", buildsWithSwitch)
        assertTrue("unsigned release is called out", app.contains("UNSIGNED"))
    }

    @Test
    fun `configuration-cache hazards are removed from the build scripts`() {
        val app = repoFile("app/build.gradle.kts").readText().replace("\r\n", "\n")
        val root = repoFile("build.gradle.kts").readText().replace("\r\n", "\n")
        assertFalse(
            "taskNames is not a configuration input",
            app.lineSequence().any { line ->
                line.contains("gradle.startParameter.taskNames") && !line.trimStart().startsWith("//")
            },
        )
        assertFalse(
            "no availableProcessors at configuration",
            root.lineSequence().any { line ->
                line.contains("availableProcessors()") && !line.trimStart().startsWith("//")
            },
        )
        assertTrue("bundle mode is an explicit property", app.contains("rikkahub.buildBundle"))
        assertTrue("universal-apk duplication is opt-in", app.contains("rikkahub.universalApk"))
        assertTrue("test fork count is explicit/env-driven", root.contains("RIKKAHUB_TEST_FORKS"))
    }

    @Test
    fun `R8 keep rules and the baseline profile stay shipped and documented`() {
        val app = repoFile("app/build.gradle.kts").readText().replace("\r\n", "\n")
        assertTrue("release optimization is enabled", app.contains("optimization {") && app.contains("enable = true"))
        assertTrue(
            "the curated R8 rules are a shipped source set",
            repoFile("app/src/main/keepRules/rikkahub.keep").isFile,
        )
        val doc = repoFile("docs/references/startup-baseline.md")
        assertTrue("baseline profile is shipped", repoFile("app/src/main/baselineProfiles/baseline-prof.txt").isFile)
        assertTrue("the doc says it is shipped", doc.readText().replace("\r\n", "\n").contains("Shipped at"))
    }
}
