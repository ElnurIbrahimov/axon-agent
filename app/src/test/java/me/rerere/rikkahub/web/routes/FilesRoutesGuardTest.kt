package me.rerere.rikkahub.web.routes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * Guard tests for the file-route hardening: only the allowlisted folders are served,
 * credential stores are refused and scriptable content is neutralized on the same-origin
 * file server.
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
        // web-ui consumes this route for chat media: attachments and avatars (upload/), made
        // pictures (images/), videos, and show_image pictures in the agent home or workspace files.
        assertTrue(isServedFilesRoutePath("upload/1234-abcd.png"))
        assertTrue(isServedFilesRoutePath("upload/5678-efgh.pdf"))
        assertTrue(isServedFilesRoutePath("images/hero.jpg"))
        assertTrue(isServedFilesRoutePath("videos/v1.mp4"))
        assertTrue(isServedFilesRoutePath("workspace/charts/sales.png"))
        assertTrue(isServedFilesRoutePath("workspaces/w1/files/shot.webp"))
        // a file merely NAMED datastore is not a credential directory
        assertTrue(isServedFilesRoutePath("upload/datastore.png"))
        // nothing in the web UI asks for these, so they are no longer served
        assertFalse(isServedFilesRoutePath("tool_outputs/1710000000.txt"))
        assertFalse(isServedFilesRoutePath("workspaces/w1/files/file.md"))
        assertFalse(isServedFilesRoutePath("skills/my-skill/SKILL.md"))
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
        // not credential stores (the agent's file tools use them); the route's allowlist decides serving
        assertFalse(isDeniedFilesRoutePath("skills/my-skill/SKILL.md"))
        assertFalse(isDeniedFilesRoutePath("fonts/inter.ttf"))
        assertFalse(isDeniedFilesRoutePath("videos/v1.mp4"))
    }

    @Test
    fun `traversal and malformed paths are not served`() {
        assertFalse(isServedFilesRoutePath("upload/../datastore/settings.preferences_pb"))
        assertFalse(isServedFilesRoutePath("upload/./a.png"))
        assertFalse(isServedFilesRoutePath("/upload/a.png"))
        assertFalse(isServedFilesRoutePath("upload//a.png"))
        assertFalse(isServedFilesRoutePath("upload/"))
        assertFalse(isServedFilesRoutePath("upload"))
        assertFalse(isServedFilesRoutePath(""))
        // a backslash is an ordinary name character on the phone, never a separator here
        assertFalse(isServedFilesRoutePath("upload\\a.png"))
        // folder names match exactly: the phone's storage is case-sensitive
        assertFalse(isServedFilesRoutePath("Upload/a.png"))
        assertFalse(isServedFilesRoutePath("uploadX/a.png"))
    }

    @Test
    fun `symlinked file escaping the root is not served`() {
        val base = Files.createTempDirectory("filesroutes-containment")
        try {
            val root = Files.createDirectory(base.resolve("files"))
            val upload = Files.createDirectory(root.resolve("upload"))
            val outside = Files.createDirectory(base.resolve("outside"))
            val secret = Files.writeString(outside.resolve("secret.png"), "x")
            val link: Path? = try {
                Files.createSymbolicLink(upload.resolve("link.png"), secret)
            } catch (_: IOException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            }
            Assume.assumeTrue("symlinks unavailable on this host", link != null)
            assertNull(servedFile(root.toFile(), "upload/link.png"))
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
