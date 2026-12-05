package me.rerere.workspace

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Deleting a symlink in the file browser deleted what it pointed at: the path was resolved to
 * its canonical target first, and a recursive delete walked through links into other folders.
 * A link is now deleted as a link, and a tree delete never follows one. Creating symlinks needs
 * Developer Mode or admin rights on Windows, so each case is skipped where links cannot be made.
 */
class WorkspaceFileSystemDeleteSymlinkTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val fs = WorkspaceFileSystem()
    private lateinit var root: File
    private lateinit var outside: File

    @Before
    fun setUp() {
        root = tempFolder.newFolder("workspace")
        outside = tempFolder.newFolder("outside")
    }

    private fun symlinksWork(): Boolean = try {
        val probe = File(tempFolder.root, "probe-link").toPath()
        Files.createSymbolicLink(probe, outside.toPath())
        Files.delete(probe)
        true
    } catch (e: Exception) {
        false
    }

    private fun link(at: File, to: File) {
        Assume.assumeTrue("symlinks cannot be created here", symlinksWork())
        Files.createSymbolicLink(at.toPath(), to.toPath())
    }

    @Test
    fun `a path that lands on the root itself is refused`() {
        File(root, "a").mkdirs()
        File(root, "keep.txt").writeText("still here")

        assertThrows(IllegalArgumentException::class.java) { fs.delete(root, "a/..", recursive = true) }

        assertEquals("still here", File(root, "keep.txt").readText(Charsets.UTF_8))
    }

    @Test
    fun `deleting a link keeps its target`() {
        val target = File(root, "notes.txt").apply { writeText("keep me") }
        link(File(root, "shortcut.txt"), target)

        assertTrue(fs.delete(root, "shortcut.txt"))

        assertFalse("the link is gone", Files.exists(File(root, "shortcut.txt").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep me", target.readText(Charsets.UTF_8))
    }

    @Test
    fun `deleting a link to a folder keeps the folder`() {
        val folder = File(root, "photos").apply { mkdirs() }
        File(folder, "a.jpg").writeText("pixels")
        link(File(root, "photos-link"), folder)

        assertTrue(fs.delete(root, "photos-link", recursive = true))

        assertFalse(Files.exists(File(root, "photos-link").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("pixels", File(folder, "a.jpg").readText(Charsets.UTF_8))
    }

    @Test
    fun `a recursive delete never follows a link out of the tree`() {
        File(outside, "private.txt").writeText("not yours")
        val dir = File(root, "project").apply { mkdirs() }
        File(dir, "main.py").writeText("print(1)")
        link(File(dir, "escape"), outside)

        assertTrue(fs.delete(root, "project", recursive = true))

        assertFalse(dir.exists())
        assertEquals("not yours", File(outside, "private.txt").readText(Charsets.UTF_8))
    }

    @Test
    fun `a path through a link that leaves the root is refused`() {
        File(outside, "private.txt").writeText("not yours")
        link(File(root, "out"), outside)

        assertThrows(IllegalArgumentException::class.java) { fs.delete(root, "out/private.txt") }

        assertEquals("not yours", File(outside, "private.txt").readText(Charsets.UTF_8))
    }

    @Test
    fun `a move over a folder never follows a link inside it out of the tree`() {
        File(outside, "private.txt").writeText("not yours")
        File(root, "new").apply { mkdirs() }.let { File(it, "main.py").writeText("print(2)") }
        val old = File(root, "old").apply { mkdirs() }
        link(File(old, "escape"), outside)

        fs.move(root, "new", "old", overwrite = true)

        assertEquals("print(2)", File(root, "old/main.py").readText(Charsets.UTF_8))
        assertEquals("not yours", File(outside, "private.txt").readText(Charsets.UTF_8))
    }

    @Test
    fun `a move over a link replaces the link and keeps the folder it pointed at`() {
        val folder = File(root, "photos").apply { mkdirs() }
        File(folder, "a.jpg").writeText("pixels")
        link(File(root, "photos-link"), folder)
        File(root, "note.txt").writeText("moved")

        fs.move(root, "note.txt", "photos-link", overwrite = true)

        assertFalse(Files.isSymbolicLink(File(root, "photos-link").toPath()))
        assertEquals("moved", File(root, "photos-link").readText(Charsets.UTF_8))
        assertEquals("pixels", File(folder, "a.jpg").readText(Charsets.UTF_8))
    }

    @Test
    fun `a move onto the root itself is refused`() {
        File(root, "keep.txt").writeText("still here")
        File(root, "a").mkdirs()
        File(root, "b.txt").writeText("b")

        assertThrows(IllegalArgumentException::class.java) { fs.move(root, "b.txt", "a/..", overwrite = true) }

        assertEquals("still here", File(root, "keep.txt").readText(Charsets.UTF_8))
    }

    @Test
    fun `a move onto itself or a folder holding it is refused before anything is deleted`() {
        // Overwriting "a" with "a/b" deleted "a" (and "a/b" in it) first, then the rename failed.
        File(root, "a/b").mkdirs()
        File(root, "a/b/notes.txt").writeText("mine")

        assertThrows(IllegalArgumentException::class.java) { fs.move(root, "a/b", "a", overwrite = true) }
        assertThrows(IllegalArgumentException::class.java) { fs.move(root, "a/b", "a/b", overwrite = true) }

        assertEquals("mine", File(root, "a/b/notes.txt").readText(Charsets.UTF_8))
    }

    @Test
    fun `deleting a workspace or its temp folders never follows a link out of the tree`() {
        File(outside, "private.txt").writeText("not yours")
        val manager = WorkspaceManager(tempFolder.newFolder("base"))
        manager.ensureWorkspace("w")
        val linux = manager.linuxDir("w")
        File(linux, "tmp").mkdirs()
        link(File(linux, "tmp/dl"), outside)

        manager.cleanupAllTempDirs()
        assertEquals("not yours", File(outside, "private.txt").readText(Charsets.UTF_8))

        link(File(linux, "sdcard"), outside)
        assertTrue(manager.deleteWorkspace("w"))

        assertFalse(manager.workspaceDir("w").exists())
        assertEquals("not yours", File(outside, "private.txt").readText(Charsets.UTF_8))
    }
}
