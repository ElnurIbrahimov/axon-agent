package me.rerere.workspace

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Workspace writes go through PRoot, which follows guest symlinks, while the approval check reads
 * only the literal path. A link under /workspace pointing at /skills (from an approved `ln -s` or
 * a cloned repo) let an unapproved write plant an auto-loaded SKILL.md. The walk reports any link
 * on the way. Creating real symlinks needs admin rights on Windows, so a folder named "link"
 * stands in for one through the injected predicate; production uses Files.isSymbolicLink.
 */
class RootfsSymlinkCrossingTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val root = "test-workspace"
    private val isLink: (File) -> Boolean = { it.name == "link" }

    private fun manager() = WorkspaceManager(baseDir = tempFolder.newFolder("workspaces")).also { it.ensureWorkspace(root) }

    @Test
    fun `a path through a link is reported`() {
        val manager = manager()
        File(manager.filesDir(root), "link/weather").mkdirs()

        assertTrue(manager.rootfsPathCrossesSymlink(root, "/workspace/link/weather/SKILL.md", isLink))
        assertTrue(manager.rootfsPathCrossesSymlink(root, "/workspace/link", isLink))
    }

    @Test
    fun `an ordinary path, existing or new, is not`() {
        val manager = manager()
        File(manager.filesDir(root), "notes").mkdirs()

        assertFalse(manager.rootfsPathCrossesSymlink(root, "/workspace/notes/today.md", isLink))
        assertFalse(manager.rootfsPathCrossesSymlink(root, "/workspace/new/dir/file.txt", isLink))
    }

    @Test
    fun `an unresolvable path fails closed`() {
        assertTrue(manager().rootfsPathCrossesSymlink(root, "relative/path", isLink))
    }
}
