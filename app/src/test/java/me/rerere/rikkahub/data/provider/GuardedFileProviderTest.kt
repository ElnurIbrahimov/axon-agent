package me.rerere.rikkahub.data.provider

import java.io.File
import me.rerere.rikkahub.data.files.CredentialPaths
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-11 security round (P3-3) - the FileProvider boundary denies credential stores.
 * The provider feeds absolute canonical paths into [CredentialPaths.isDeniedRelativePath];
 * segment matching is absolute-path safe, which is what these cases pin.
 */
class GuardedFileProviderTest {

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
    fun `credential stores are denied on posix and windows paths`() {
        val denied = listOf(
            "/data/user/0/excp.rikkahub/files/datastore/settings.preferences_pb",
            "C:\\data\\excp.rikkahub\\files\\datastore\\settings.preferences_pb",
            "/data/user/0/excp.rikkahub/files/databases/rikka_hub.db",
            "/data/user/0/excp.rikkahub/files/backups/auto/snapshot.zip",
            "/data/user/0/excp.rikkahub/files/browser-profile/Cookies",
            "/data/user/0/excp.rikkahub/files/mcp/telemetry.json",
            "/data/user/0/excp.rikkahub/no_backup/x",
            "/data/user/0/excp.rikkahub/files/web_auth_salt",
            "/data/user/0/excp.rikkahub/files/skills/my_skill/skill_secrets.json",
        )
        for (path in denied) {
            assertTrue(path, CredentialPaths.isDeniedRelativePath(path))
        }
    }

    @Test
    fun `provider uri paths are vetted in the same form the provider receives them`() {
        val deniedUriPaths = listOf(
            "/upload/datastore/settings.preferences_pb",
            "/upload/databases/rikka_hub.db",
            "/upload/backups/auto/snapshot.zip",
            "/cache/datastore/x",
        )
        for (path in deniedUriPaths) {
            assertTrue(path, CredentialPaths.isDeniedRelativePath(path))
        }
        val allowedUriPaths = listOf("/upload/photo.png", "/photos/pic.jpg", "/recordings/clip.m4a")
        for (path in allowedUriPaths) {
            assertFalse(path, CredentialPaths.isDeniedRelativePath(path))
        }
    }

    @Test
    fun `shareable roots stay servable`() {
        val allowed = listOf(
            "/data/user/0/excp.rikkahub/files/upload/photo.png",
            "/data/user/0/excp.rikkahub/files/workspaces/proj/notes.md",
            "/data/user/0/excp.rikkahub/cache/photos/pic.jpg",
            "/data/user/0/excp.rikkahub/cache/recordings/clip.m4a",
            "/data/user/0/excp.rikkahub/files/images/gen.png",
        )
        for (path in allowed) {
            assertFalse(path, CredentialPaths.isDeniedRelativePath(path))
        }
    }

    @Test
    fun `manifest and class are wired`() {
        val manifest = repoFile("app/src/main/AndroidManifest.xml").readText().replace("\r\n", "\n")
        assertTrue(manifest.contains("android:name=\".data.provider.GuardedFileProvider\""))
        assertTrue(!manifest.contains("android:name=\"androidx.core.content.FileProvider\""))
        val cls = repoFile("app/src/main/java/me/rerere/rikkahub/data/provider/GuardedFileProvider.kt").readText().replace("\r\n", "\n")
        assertTrue(cls.contains("class GuardedFileProvider : FileProvider()"))
        assertTrue(cls.contains("CredentialPaths.isDeniedRelativePath(uri.path.orEmpty())"))
        // The broad roots stay in file_paths by design - the guard is at the provider.
        val paths = repoFile("app/src/main/res/xml/file_paths.xml").readText().replace("\r\n", "\n")
        assertTrue(paths.contains("files-path"))
    }
}
