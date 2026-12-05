package me.rerere.rikkahub.platform

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P2.1.4 (first slice) - RouteActivity no longer owns application-wide
 * image infrastructure or the exported quick-action caller gate; both have their own homes.
 * The remaining routing-table extraction is tracked in the plan.
 */
class RouteActivityExtractionTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `Coil configuration lives in its own file`() {
        val activity = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertFalse("RouteActivity no longer builds an ImageLoader", activity.contains("ImageLoader.Builder("))
        assertFalse(activity.contains("setSingletonImageLoaderFactory"))
        assertTrue("RouteActivity calls the extracted helper", activity.contains("ConfigureAppImageLoader(okHttpClient)"))

        val loader = repoFile("app/src/main/java/me/rere/rikkahub/ui/AppImageLoader.kt".replace("me/rere/", "me/rerere/"))
        assertTrue("image loader helper exists", loader.isFile)
        val text = loader.readText().replace("\r\n", "\n")
        assertTrue(text.contains("fun ConfigureAppImageLoader("))
        assertTrue("HTTP fetcher with cache strategy", text.contains("OkHttpNetworkFetcherFactory("))
        assertTrue("animated/GIF path kept", text.contains("AnimatedImageDecoder") && text.contains("GifDecoder"))
        assertTrue("SVG support kept", text.contains("SvgDecoder"))
    }

    @Test
    fun `the quick-action caller gate lives in the security package`() {
        val activity = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertFalse(
            "RouteActivity no longer owns the caller gate",
            activity.contains("private fun isTrustedQuickActionCaller"),
        )
        assertFalse(
            "RouteActivity no longer resolves HOME packages itself",
            activity.contains("homeAppPackages(packageManager)"),
        )
        assertTrue("gate is imported and called", activity.contains("isTrustedQuickActionCaller()"))

        val gate = repoFile("app/src/main/java/me/rerere/rikkahub/security/QuickActionCallerGate.kt")
        assertTrue("gate file exists", gate.isFile)
        val text = gate.readText().replace("\r\n", "\n")
        assertTrue(text.contains("fun Activity.isTrustedQuickActionCaller()"))
        assertTrue("all three caller fallbacks stay", text.contains("callingActivity?.packageName"))
        assertTrue(text.contains("callingPackage"))
        assertTrue(text.contains("launchedFromPackage"))
        assertTrue("the shared trust rule is used", text.contains("isTrustedShortcutCaller("))
    }
}
