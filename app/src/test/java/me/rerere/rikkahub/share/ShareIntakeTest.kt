package me.rerere.rikkahub.share

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M33 - rich share intake: manifest filters, Uri parsing, batch fan-out. */
class ShareIntakeTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `manifest accepts single and multiple media shares`() {
        val manifest = repoFile("app/src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue(manifest.contains("android.intent.action.SEND_MULTIPLE"))
        assertTrue(manifest.contains("android:mimeType=\"image/*\""))
        assertTrue(manifest.contains("android:mimeType=\"video/*\""))
        assertTrue(manifest.contains("android:mimeType=\"audio/*\""))
    }

    @Test
    fun `route reads streams as uris and fans out through the page`() {
        val route = repoFile("app/src/main/java/me/rerere/rikkahub/RouteActivity.kt").readText().replace("\r\n", "\n")
        assertTrue(route.contains("Intent.ACTION_SEND_MULTIPLE -> Screen.ShareHandler("))
        // EXTRA_STREAM is a Parcelable Uri - getStringExtra silently returned null.
        assertTrue(route.contains("IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM"))
        assertTrue(route.contains("IntentCompat.getParcelableArrayListExtra(this, Intent.EXTRA_STREAM"))
        assertTrue(route.contains("data class ShareHandler(val text: String, val streamUris: List<String> = emptyList())"))
        assertTrue(route.contains("images = key.streamUris"))

        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/share/handler/ShareHandlerPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("initFiles = images.map { it.toUri() }"))
        assertTrue(page.contains("images.take(3)"))
    }
}
