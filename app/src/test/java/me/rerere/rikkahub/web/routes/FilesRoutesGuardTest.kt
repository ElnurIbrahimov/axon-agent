package me.rerere.rikkahub.web.routes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Guard tests for the phase-3 file-route hardening: credential stores are refused and
 * scriptable content is neutralized on the same-origin file server.
 */
class FilesRoutesGuardTest {

    @Test
    fun `credential stores are denied`() {
        assertTrue(isDeniedFilesRoutePath("datastore/settings.preferences_pb"))
        assertTrue(isDeniedFilesRoutePath("datastore/anything"))
        assertTrue(isDeniedFilesRoutePath("foo/bar.preferences_pb"))
        assertTrue(isDeniedFilesRoutePath("no_backup/secrets.preferences_pb"))
        assertTrue(isDeniedFilesRoutePath("shared_prefs/settings.xml"))
        assertTrue(isDeniedFilesRoutePath("databases/rikka_hub.db"))
        assertTrue(isDeniedFilesRoutePath("backups/auto/auto_2026-09-30.zip"))
        // case-insensitive + backslash-tolerant
        assertTrue(isDeniedFilesRoutePath("DataStore/Settings.preferences_pb"))
        assertTrue(isDeniedFilesRoutePath("datastore\\settings.preferences_pb"))
    }

    @Test
    fun `chat file paths stay served`() {
        // web-ui consumes this route for chat file links (upload/, images/, tool_outputs/).
        assertFalse(isDeniedFilesRoutePath("upload/1234-abcd.png"))
        assertFalse(isDeniedFilesRoutePath("images/hero.jpg"))
        assertFalse(isDeniedFilesRoutePath("tool_outputs/1710000000.txt"))
        assertFalse(isDeniedFilesRoutePath("workspaces/w1/file.md"))
        // a file merely NAMED datastore is not a credential directory
        assertFalse(isDeniedFilesRoutePath("upload/datastore.png"))
    }

    @Test
    fun `scriptable content types are neutralized`() {
        assertEquals("text/plain; charset=utf-8", neutralizeScriptableContentType("text/html"))
        assertEquals("text/plain; charset=utf-8", neutralizeScriptableContentType("text/html; charset=utf-8"))
        assertEquals("text/plain; charset=utf-8", neutralizeScriptableContentType("image/svg+xml"))
        assertEquals("text/plain; charset=utf-8", neutralizeScriptableContentType("application/xhtml+xml"))
        assertEquals("text/plain; charset=utf-8", neutralizeScriptableContentType("text/xml"))
        assertEquals("text/plain; charset=utf-8", neutralizeScriptableContentType("application/javascript"))
        assertEquals("text/plain; charset=utf-8", neutralizeScriptableContentType("Text/HTML"))
    }

    @Test
    fun `non-scriptable content types pass through unchanged`() {
        assertEquals("image/png", neutralizeScriptableContentType("image/png"))
        assertEquals("image/jpeg", neutralizeScriptableContentType("image/jpeg"))
        assertEquals("application/pdf", neutralizeScriptableContentType("application/pdf"))
        assertEquals("text/plain", neutralizeScriptableContentType("text/plain"))
        assertEquals("application/octet-stream", neutralizeScriptableContentType("application/octet-stream"))
        assertEquals("text/markdown", neutralizeScriptableContentType("text/markdown"))
    }

    @Test
    fun `deep-10 credential additions are denied`() {
        // 07-F4: the salt is written to the filesDir root and used to be served.
        assertTrue(isDeniedFilesRoutePath("web_auth_salt"))
        assertTrue(isDeniedFilesRoutePath("browser-profile/Default/Cookies"))
        assertTrue(isDeniedFilesRoutePath("known_hosts"))
        assertTrue(isDeniedFilesRoutePath("mcp/telemetry.json"))
        assertTrue(isDeniedFilesRoutePath("cost/budget_alerts.json"))
        assertTrue(isDeniedFilesRoutePath("model_metadata.json"))
        // the user-facing surfaces stay servable
        assertFalse(isDeniedFilesRoutePath("skills/my-skill/SKILL.md"))
        assertFalse(isDeniedFilesRoutePath("fonts/inter.ttf"))
        assertFalse(isDeniedFilesRoutePath("videos/v1.mp4"))
    }

    @Test
    fun `containment needs a separator boundary`() {
        val root = File("/data/user/0/app/files").path
        assertTrue(isWithinFilesDir(root, root))
        assertTrue(isWithinFilesDir(root + File.separator + "upload/1.png", root))
        assertFalse(isWithinFilesDir(root + "X/1.png", root))
        assertFalse(isWithinFilesDir(root + "-backup/1.png", root))
        assertFalse(isWithinFilesDir(File("/data/user/0/app/other").path, root))
    }

    @Test
    fun `symlinked file escaping the root fails canonical containment`() {
        val base = Files.createTempDirectory("filesroutes-containment")
        try {
            val root = Files.createDirectory(base.resolve("files"))
            val outside = Files.createDirectory(base.resolve("outside"))
            val secret = Files.writeString(outside.resolve("secret.txt"), "x")
            val link = runCatching { Files.createSymbolicLink(root.resolve("link.txt"), secret) }.getOrNull()
            Assume.assumeTrue("symlinks unavailable on this host", link != null)
            assertFalse(isWithinFilesDir(link!!.toFile().canonicalPath, root.toFile().canonicalPath))
        } finally {
            base.toFile().deleteRecursively()
        }
    }

    @Test
    fun `upload route caps parts and aggregate bytes`() {
        val src = File("src/main/java/me/rerere/rikkahub/web/routes/FilesRoutes.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("MAX_UPLOAD_PARTS = 32"))
        assertTrue(src.contains("MAX_UPLOAD_TOTAL_BYTES = 64 * 1024 * 1024"))
        assertTrue(src.contains("if (partCount > MAX_UPLOAD_PARTS)"))
        assertTrue(src.contains("if (totalBytes > MAX_UPLOAD_TOTAL_BYTES)"))
    }
}
