package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Ten-lens 03-P1 pin — the content:// branch of the file tools must refuse app-credential
 * stores reachable through the app's own FileProvider (same-UID access bypasses URI
 * grants, so structural validation alone is not enough). An own address follows the rules of the
 * real path behind it: what the tools may not change by path, they may not change by address.
 */
class ContentUriOwnProviderGuardTest {

    @get:Rule val posixPaths = me.rerere.rikkahub.testsupport.PosixPathRule()

    private val authority = "excp.rikkahub.fileprovider"

    private fun verdict(uri: String, write: Boolean): String? =
        ContentUriSafetyGuard.checkOwnProvider(uri, authority, write)?.code

    /** Files whose text loads into later prompts, as the app's own provider serves them. */
    private val promptLoaded = listOf(
        "upload/skills/notes/SKILL.md",
        "upload/forge/draft/SKILL.md",
        "upload/workspaces/w1/files/AGENTS.md",
        "upload/workspaces/w1/files/sub/agents.md",
        "upload/workspaces/w1/linux/etc/hosts",
    )

    @Test
    fun `an own address of a prompt loaded file is refused for writing and stays readable`() {
        for (path in promptLoaded) {
            val uri = "content://$authority/$path"
            assertEquals("write to $path", "path_protected", verdict(uri, write = true))
            assertNull("read of $path", verdict(uri, write = false))
        }
    }

    @Test
    fun `every spelling of the same address gets the same answer`() {
        val spellings = listOf(
            // Encoded letters and separators; the provider decodes both parts once.
            "content://$authority/upload/%73kills/notes/SKILL.md",
            "content://$authority/upload/skills%2Fnotes%2FSKILL.md",
            "content://$authority/%75pload/skills/notes/SKILL.md",
            // Dots and double slashes collapse in the real path.
            "content://$authority/upload/./skills/notes/SKILL.md",
            "content://$authority/upload//skills//notes/SKILL.md",
            "content://$authority/upload/%2E/skills/notes/SKILL.md",
            // Android ignores a query and a fragment, and matches the authority decoded.
            "content://$authority/upload/workspaces/w1/files/AGENTS.md?x=1",
            "content://$authority/upload/workspaces/w1/files/AGENTS.md#top",
            "content://EXCP.rikkahub.fileprovider/upload/skills/notes/SKILL.md",
            "content://excp%2Erikkahub.fileprovider/upload/skills/notes/SKILL.md",
            "content://0@$authority/upload/skills/notes/SKILL.md",
        )
        for (uri in spellings) assertEquals(uri, "path_protected", verdict(uri, write = true))
        // A climb with '..' and a broken escape are refused as such, as on a normal path.
        for (uri in listOf(
            "content://$authority/upload/images/../skills/notes/SKILL.md",
            "content://$authority/upload/images/%2E%2E/skills/notes/SKILL.md",
            "content://$authority/upload/%73kills/notes/%zz.md",
        )) assertNotNull(uri, verdict(uri, write = true))
    }

    @Test
    fun `an own address becomes the path behind it and keeps a plus sign`() {
        fun path(address: String) = ContentUriSafetyGuard.ownProviderPath("content://$authority/$address", authority)
        val app = "/data/user/0/${BuildConfig.APPLICATION_ID}"
        assertEquals("$app/files/images/a+b c.png", path("upload/images/a+b%20c.png"))
        assertEquals("$app/cache/x.zip", path("cache/x.zip"))
        assertEquals("$app/cache/photos/1.jpg", path("photos/1.jpg"))
        assertEquals("$app/cache/recordings/1.m4a", path("recordings/1.m4a"))
        assertEquals("/storage/emulated/0/Download/n.txt", path("external/Download/n.txt"))
        assertEquals("/storage/emulated/0/Android/data/${BuildConfig.APPLICATION_ID}/files/n.txt", path("external_files/n.txt"))
        assertNull(path("somewhere/n.txt"))
        assertNull(ContentUriSafetyGuard.ownProviderPath("content://media/external/images/media/1", authority))
    }

    @Test
    fun `a root the provider does not serve is refused`() {
        for (write in listOf(true, false)) {
            assertEquals("path_blocked", verdict("content://$authority/somewhere/n.txt", write))
        }
    }

    @Test
    fun `the app's own documents provider is read only for the file tools`() {
        val doc = "content://${ContentUriSafetyGuard.OWN_DOCUMENTS_AUTHORITY}/document/ws%2Fw1%2Fnotes.md"
        val refused = ContentUriSafetyGuard.checkOwnProvider(doc, authority, write = true)
        assertEquals("path_protected", refused?.code)
        assertTrue(refused!!.detail, "use the workspace path" in refused.detail)
        assertNull(ContentUriSafetyGuard.checkOwnProvider(doc, authority, write = false))
    }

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
            assertEquals("must be refused: $uri", "path_blocked", verdict(uri, write = false))
            assertEquals("must be refused: $uri", "path_blocked", verdict(uri, write = true))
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
            assertNull("must stay allowed: $uri", verdict(uri, write = false))
            assertNull("must stay allowed: $uri", verdict(uri, write = true))
        }
    }

    @Test
    fun `foreign providers and non-content inputs are out of scope`() {
        assertNull(
            ContentUriSafetyGuard.checkOwnProvider(
                "content://com.dropbox.android.documents/tree/x/upload/datastore/y",
                authority,
                write = true,
            ),
        )
        assertNull(ContentUriSafetyGuard.checkOwnProvider("/data/data/x/files/datastore/y", authority, write = true))
        assertNull(ContentUriSafetyGuard.checkOwnProvider(null, authority, write = true))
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
