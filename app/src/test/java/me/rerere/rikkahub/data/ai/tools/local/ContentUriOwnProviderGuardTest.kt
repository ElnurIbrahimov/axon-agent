package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Ten-lens 03-P1 pin — the content:// branch of the file tools must refuse app-credential
 * stores reachable through the app's own FileProvider (same-UID access bypasses URI
 * grants, so structural validation alone is not enough).
 */
class ContentUriOwnProviderGuardTest {

    private val authority = "excp.rikkahub.fileprovider"

    @Test
    fun `own provider credential paths are refused`() {
        val denied = listOf(
            "content://$authority/upload/datastore/settings.preferences_pb",
            "content://$authority/upload/datastore",
            "content://$authority/upload/browser-profile/Cookies",
            "content://$authority/upload/mcp/telemetry.json",
            "content://$authority/upload/cost/budget_alerts.json",
            "content://$authority/upload/web_auth_salt",
            "content://$authority/upload/known_hosts",
            "content://$authority/upload/skill_secrets.json",
            "content://$authority/upload/backups/auto/snapshot.zip",
            // Percent-encoded segment must decode before matching.
            "content://$authority/upload/data%73tore/settings.preferences_pb",
        )
        for (uri in denied) {
            assertNotNull("must be refused: $uri", ContentUriSafetyGuard.checkOwnProvider(uri, authority))
        }
    }

    @Test
    fun `own provider user files stay allowed`() {
        val allowed = listOf(
            "content://$authority/upload/images/photo.png",
            "content://$authority/upload/tool_outputs/abc.txt",
            "content://$authority/upload/workspaces/ws/readme.md",
            "content://$authority/cache/temp_restore_1.zip",
            "content://$authority/photos/1.jpg",
            "content://$authority/recordings/1.m4a",
        )
        for (uri in allowed) {
            assertNull("must stay allowed: $uri", ContentUriSafetyGuard.checkOwnProvider(uri, authority))
        }
    }

    @Test
    fun `foreign providers and non-content inputs are out of scope`() {
        assertNull(
            ContentUriSafetyGuard.checkOwnProvider(
                "content://com.dropbox.android.documents/tree/x/upload/datastore/y",
                authority,
            ),
        )
        assertNull(ContentUriSafetyGuard.checkOwnProvider("/data/data/x/files/datastore/y", authority))
        assertNull(ContentUriSafetyGuard.checkOwnProvider(null, authority))
    }

    @Test
    fun `every file-tool content branch runs the own-provider check`() {
        // Source pin: a future content:// branch that forgets the guard is a regression.
        val ops = File("src/main/java/me/rerere/rikkahub/data/ai/tools/local/FileManagerContentOps.kt").readText().replace("\r\n", "\n")
        assertTrue("FileManagerContentOps must run checkOwnProvider", ops.contains("checkOwnProvider("))
        val write = File("src/main/java/me/rerere/rikkahub/data/ai/tools/local/WriteFileTool.kt").readText().replace("\r\n", "\n")
        assertTrue("WriteFileTool must run checkOwnProvider", write.contains("checkOwnProvider("))
        val open = File("src/main/java/me/rerere/rikkahub/data/ai/tools/local/OpenFileTool.kt").readText().replace("\r\n", "\n")
        assertTrue("OpenFileTool must run checkOwnProvider", open.contains("checkOwnProvider("))
        val archive = File("src/main/java/me/rerere/rikkahub/data/ai/tools/local/ArchiveTools.kt").readText().replace("\r\n", "\n")
        assertTrue("ArchiveTools must run checkOwnProvider", archive.contains("checkOwnProvider("))
    }
}
