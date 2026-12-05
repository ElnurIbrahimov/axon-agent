package me.rerere.rikkahub.platform

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.5.8 - the `foss` distribution flavor.
 *
 * The flavor must actually strip the sensitive capabilities (merged-manifest removal), use
 * its own package suffix, and the tooling/CI must point at the `Full` variant names that the
 * flavor dimension introduces. A stale `assembleDebug`/`testDebugUnitTest` reference would
 * break CI silently, so those are pinned too.
 */
class FossFlavorTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `the flavor dimension and foss variant are declared`() {
        val app = repoFile("app/build.gradle.kts").readText().replace("\r\n", "\n")
        assertTrue(app.contains("flavorDimensions += \"distribution\""))
        assertTrue(app.contains("create(\"full\")"))
        assertTrue(app.contains("create(\"foss\")"))
        assertTrue(app.contains("applicationIdSuffix = \".foss\""))
        assertTrue(app.contains("versionNameSuffix = \"-foss\""))
    }

    @Test
    fun `the foss manifest removes the sensitive capabilities`() {
        val manifest = repoFile("app/src/foss/AndroidManifest.xml")
        assertTrue("foss manifest exists", manifest.isFile)
        val text = manifest.readText().replace("\r\n", "\n")
        listOf(
            "android.permission.READ_SMS",
            "android.permission.SEND_SMS",
            "android.permission.READ_CALL_LOG",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
        ).forEach { permission ->
            assertTrue(
                "$permission must be removed in foss",
                text.contains("android:name=\"$permission\" tools:node=\"remove\""),
            )
        }
        assertTrue(
            "accessibility service is removed in foss",
            text.contains("android:name=\".service.RikkaAccessibilityService\"") &&
                text.contains("tools:node=\"remove\""),
        )
        // Core chat permissions stay available in the full manifest.
        val main = repoFile("app/src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue(main.contains("android.permission.CAMERA"))
        assertTrue(main.contains("android.permission.RECORD_AUDIO"))
    }

    @Test
    fun `tooling and CI use the Full variant task names`() {
        val files = listOf(
            "tools/verify.sh",
            "tools/release.sh",
            "tools/verify-instrumented.sh",
            ".github/workflows/verify-fast.yml",
            ".github/workflows/verify-nightly.yml",
        )
        val stale = listOf(
            ":app:assembleDebug",
            ":app:testDebugUnitTest",
            ":app:lintDebug",
            ":app:assembleRelease",
            ":app:compileDebugKotlin",
            ":app:assembleBenchmark",
            ":app:connectedDebugAndroidTest",
        )
        val problems = mutableListOf<String>()
        files.forEach { relative ->
            val text = repoFile(relative).readText().replace("\r\n", "\n")
            stale.forEach { old ->
                if (text.contains(old)) problems += "$relative still references $old"
            }
        }
        assertTrue("tooling must use the Full variant tasks:\n${problems.joinToString("\n")}", problems.isEmpty())
        assertTrue(repoFile("tools/verify.sh").readText().replace("\r\n", "\n").contains(":app:testFullDebugUnitTest"))
        assertTrue(repoFile("tools/release.sh").readText().replace("\r\n", "\n").contains(":app:assembleFullRelease"))
        assertTrue(repoFile("tools/release.sh").readText().replace("\r\n", "\n").contains("outputs/apk/full/release"))
    }

    @Test
    fun `the distribution doc describes the shipped variant`() {
        val doc = repoFile("docs/references/distribution-and-permissions.md").readText().replace("\r\n", "\n")
        assertTrue("foss is described as shipped", doc.contains("foss` product flavor (shipped"))
        assertTrue("build commands are named", doc.contains("assembleFossDebug"))
        assertTrue("the full default is named", doc.contains("assembleFullRelease"))
        assertFalse("the stale not-shipped claim is gone", doc.contains("No `foss` product flavor is shipped yet"))
    }
}
