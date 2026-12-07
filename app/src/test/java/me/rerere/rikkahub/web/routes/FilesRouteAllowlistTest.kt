package me.rerere.rikkahub.web.routes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * The web file routes serve an allowlist, checked on a real temporary files folder so the
 * canonical resolve (links followed) runs as it does on the phone: chat media folders whole,
 * show_image pictures in the agent home and workspace files, and nothing else.
 */
class FilesRouteAllowlistTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun filesDir(): File = tmp.newFolder("files")

    private fun put(root: File, relative: String): File =
        File(root, relative).apply {
            parentFile?.mkdirs()
            writeText("x")
        }

    /** True when the link could be made; some hosts do not allow symlinks. */
    private fun link(root: File, relative: String, target: File): Boolean {
        val at = File(root, relative).apply { parentFile?.mkdirs() }
        return try {
            Files.createSymbolicLink(at.toPath(), target.toPath())
            true
        } catch (_: IOException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        }
    }

    private fun assertServed(root: File, relative: String) {
        val served = servedFile(root, relative)
        assertNotNull(relative, served)
        assertEquals(relative, File(root, relative).canonicalPath, served!!.canonicalPath)
    }

    @Test
    fun `chat media folders are served whatever the file type`() {
        val root = filesDir()
        listOf(
            "upload/1234-abcd.pdf",
            "upload/avatar-sam.jpg",
            "upload/voice-dana.ogg",
            "images/sunset.png",
            "videos/clip-leonie.mp4",
        ).forEach { relative ->
            put(root, relative)
            assertServed(root, relative)
        }
    }

    @Test
    fun `show_image pictures in the agent home and workspace files are served`() {
        val root = filesDir()
        listOf(
            "workspace/charts/sales.png",
            "workspace/scan.JPG",
            "workspaces/dana/files/photo.jpeg",
            "workspaces/dana/files/plots/run.gif",
            "workspaces/dana/files/old.bmp",
        ).forEach { relative ->
            put(root, relative)
            assertServed(root, relative)
        }
    }

    @Test
    fun `other files in the agent home and workspaces are refused`() {
        val root = filesDir()
        listOf(
            "workspace/notes.md",
            "workspace/learnings.json",
            "workspaces/dana/files/report.txt",
            "workspaces/dana/linux/root/.bash_history",
            "workspaces/dana/linux/root/.ssh/id_ed25519",
            // a picture in the rootfs or tmp is still not a workspace user file
            "workspaces/dana/linux/root/wallpaper.png",
            "workspaces/dana/tmp/frame.png",
            "workspaces/dana/photo.png",
        ).forEach { relative ->
            put(root, relative)
            assertNull(relative, servedFile(root, relative))
        }
    }

    @Test
    fun `unlisted internal folders are refused`() {
        val root = filesDir()
        listOf(
            "web_sessions",
            "tool_trace/executions.jsonl",
            "termux-undo/bashrc.bak",
            "agent-trash/old-note.md",
            "agent-trash/old-photo.png",
            "journal/2026-12-01.json",
            "chat-trash/upload/1234-abcd.png",
            "tool_outputs/1710000000.txt",
            "skills/leonie-notes/SKILL.md",
            "fonts/inter.ttf",
            "exec/jobs.json",
        ).forEach { relative ->
            put(root, relative)
            assertNull(relative, servedFile(root, relative))
        }
    }

    @Test
    fun `credential stores inside a served folder are refused`() {
        val root = filesDir()
        listOf(
            "upload/datastore/settings.preferences_pb",
            "images/backups/auto.png",
            "upload/skill_secrets.json",
            "workspace/browser-profile/cookie.png",
        ).forEach { relative ->
            put(root, relative)
            assertNull(relative, servedFile(root, relative))
        }
    }

    @Test
    fun `a missing file or a folder is not served`() {
        val root = filesDir()
        File(root, "upload/sam").mkdirs()
        assertNull(servedFile(root, "upload/missing.png"))
        assertNull(servedFile(root, "upload/sam"))
    }

    @Test
    fun `a link in a served folder to the datastore or the journal is refused`() {
        val root = filesDir()
        val settings = put(root, "datastore/settings.preferences_pb")
        val journal = put(root, "journal/2026-12-01.json")
        val linked = link(root, "upload/key.png", settings) && link(root, "images/day.png", journal)
        Assume.assumeTrue("symlinks unavailable on this host", linked)

        assertNull(servedFile(root, "upload/key.png"))
        assertNull(servedFile(root, "images/day.png"))
    }

    @Test
    fun `a link to another served file is followed to that file`() {
        val root = filesDir()
        val picture = put(root, "images/sunset.png")
        Assume.assumeTrue("symlinks unavailable on this host", link(root, "upload/sunset-sam.png", picture))

        assertEquals(picture.canonicalPath, servedFile(root, "upload/sunset-sam.png")?.canonicalPath)
    }
}
