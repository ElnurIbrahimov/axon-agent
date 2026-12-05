package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * C3: his Download folder at /download, off by default. PRoot binds only `host:guest` (no
 * read-only bind) and the app holds All files access, so the folder itself is never bound: each
 * command gets a fresh read-only copy, and nothing a command does there reaches his folder.
 */
class WorkspaceDownloadMountTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val root = "ws"

    /** A copied file's text (temp files only; nothing here reads the app's sources). */
    private fun File.text(): String = String(Files.readAllBytes(toPath()), Charsets.UTF_8)

    /** Records the mounts each command was given; runs nothing. */
    private class RecordingRunner : WorkspaceShellRunner {
        val mounts = mutableListOf<List<WorkspaceBindMount>>()

        override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult {
            mounts += context.bindMounts
            return WorkspaceCommandResult(exitCode = 0, stdout = "", stderr = "")
        }

        override fun start(context: WorkspaceShellContext): Process = error("not used")
    }

    private fun download() = tmp.newFolder("Download").apply {
        File(this, "statement.csv").writeText("a,b\n1,2\n")
        File(this, "reports").mkdirs()
        File(this, "reports/q3.csv").writeText("q")
    }

    private fun manager(download: File, runner: WorkspaceShellRunner, maxFileBytes: Long = 64L * 1024 * 1024) =
        WorkspaceManager(
            baseDir = tmp.newFolder("workspaces"),
            shellRunner = runner,
            downloadFolder = WorkspaceDownloadFolder(download, tmp.newFolder("copies"), maxFileBytes = maxFileBytes),
        ).also { it.ensureWorkspace(root) }

    private fun RecordingRunner.download(): File? = mounts.last().singleOrNull { it.target == "/download" }?.source

    @Test
    fun bindMountReadOnlyWhenEnabled() {
        val folder = download()
        val runner = RecordingRunner()
        val manager = manager(folder, runner)

        manager.executeCommand(root, "ls")
        assertEquals("off by default", null, runner.download())
        assertFalse(manager.downloadMountEnabled(root))
        assertFalse(manager.anyDownloadMount())

        manager.setDownloadMount(root, true)
        assertTrue(manager.anyDownloadMount())
        manager.executeCommand(root, "ls /download")
        val copy = runner.download()!!
        assertNotEquals("never his folder itself", folder.canonicalFile, copy.canonicalFile)
        assertEquals("a,b\n1,2\n", File(copy, "statement.csv").text())
        assertEquals("q", File(copy, "reports/q3.csv").text())
        assertFalse("read-only", File(copy, "statement.csv").canWrite())

        // A command that writes inside /download changes only that copy; the next command gets a fresh one.
        File(copy, "statement.csv").apply { setWritable(true) }.writeText("tampered")
        File(copy, "planted.txt").writeText("x")
        manager.executeCommand(root, "ls /download")
        val next = runner.download()!!
        assertEquals("a,b\n1,2\n", File(folder, "statement.csv").text())
        assertFalse(File(folder, "planted.txt").exists())
        assertEquals("a,b\n1,2\n", File(next, "statement.csv").text())
        assertEquals("q", File(next, "reports/q3.csv").text())
        assertFalse(File(next, "planted.txt").exists())

        // The workspace's own file tools read /download from a copy too, never his folder.
        val resolved = manager.resolveRootfsPath(root, "/download/statement.csv")
        assertNotEquals(folder.canonicalFile, resolved.rootDir.canonicalFile)
        assertEquals("a,b\n1,2\n", File(resolved.rootDir, resolved.relativePath).text())

        manager.setDownloadMount(root, false)
        manager.executeCommand(root, "ls")
        assertEquals(null, runner.download())
        assertFalse(manager.anyDownloadMount())
    }

    @Test
    fun aFileOverTheCapIsLeftOut() {
        val folder = download().apply { File(this, "video.mp4").writeBytes(ByteArray(2048)) }
        val runner = RecordingRunner()
        val manager = manager(folder, runner, maxFileBytes = 1024)
        manager.setDownloadMount(root, true)
        manager.executeCommand(root, "ls /download")
        val copy = runner.download()!!
        assertTrue(File(copy, "statement.csv").exists())
        assertFalse(File(copy, "video.mp4").exists())
    }

    @Test
    fun aLinkPlantedInTheCopyIsNeverFollowedIntoHisFolder() {
        val folder = download()
        val runner = RecordingRunner()
        val manager = manager(folder, runner)
        manager.setDownloadMount(root, true)
        manager.executeCommand(root, "ls /download")
        val copy = runner.download()!!
        // Replace a copied folder with a link to his real folder, as a command could.
        val reports = File(copy, "reports")
        File(reports, "q3.csv").setWritable(true)
        assertTrue(File(reports, "q3.csv").delete() && reports.delete())
        assumeTrue("symlinks need privileges on this OS", runCatching {
            Files.createSymbolicLink(reports.toPath(), File(folder, "reports").toPath())
        }.isSuccess)
        manager.executeCommand(root, "ls /download")
        manager.executeCommand(root, "ls /download")
        manager.setDownloadMount(root, false)
        assertEquals("his file is untouched", "q", File(folder, "reports/q3.csv").text())
        assertTrue(File(folder, "statement.csv").exists())
    }

    @Test
    fun aTamperedCopyIsNotCarriedIntoTheNextOneAndLookupsKeepACommandsCopy() {
        val folder = download()
        val runner = RecordingRunner()
        val manager = manager(folder, runner)
        manager.setDownloadMount(root, true)
        manager.executeCommand(root, "ls /download")
        val first = runner.download()!!
        // C review m4: a command makes the read-only copy writable, rewrites it at the same size and
        // puts its time back: the next copy must still be his file, not the tampered one.
        val copied = File(first, "statement.csv")
        val time = copied.lastModified()
        copied.setWritable(true)
        copied.writeText("x,y\n9,9\n")
        copied.setLastModified(time)
        manager.executeCommand(root, "ls /download")
        assertEquals("a,b\n1,2\n", File(runner.download()!!, "statement.csv").text())
        // C review m7: file-tool lookups never prune the copy a running command still uses.
        val running = runner.download()!!
        repeat(3) { manager.resolveRootfsPath(root, "/download/statement.csv") }
        assertTrue("the running command's copy is still there", File(running, "statement.csv").exists())
    }

    @Test
    fun anUnchangedFileIsSharedBetweenCopiesAndANewSpillIsNeverLeftOut() {
        // Wave 5, I4: each command used to get a full copy (the link's own ctime change read as
        // tampering). A fake ctime clock stands in where the host has no unix:ctime.
        val source = tmp.newFolder("outputs").apply {
            File(this, "a.txt").writeText("alpha")
            File(this, "b.txt").writeText("beta")
        }
        val ctimes = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val folder = WorkspaceDownloadFolder(
            source, tmp.newFolder("output-copies"),
            ctimeOf = { path -> ctimes[path.toAbsolutePath().toString()] ?: 0L },
            linker = { target, existing ->
                Files.createLink(target, existing)
                val now = System.currentTimeMillis()
                ctimes[target.toAbsolutePath().toString()] = now
                ctimes[existing.toAbsolutePath().toString()] = now
            },
        )
        val first = folder.refresh(root)
        val second = folder.refresh(root)
        assertTrue("an unchanged file is the same file in the next copy", Files.isSameFile(File(first, "a.txt").toPath(), File(second, "a.txt").toPath()))
        val third = folder.refresh(root)
        assertTrue(Files.isSameFile(File(second, "b.txt").toPath(), File(third, "b.txt").toPath()))
        // A command that touched its copy after it was made: the next copy is fresh.
        ctimes[File(third, "a.txt").toPath().toAbsolutePath().toString()] = System.currentTimeMillis() + 60_000
        val fourth = folder.refresh(root)
        assertFalse(Files.isSameFile(File(third, "a.txt").toPath(), File(fourth, "a.txt").toPath()))
        assertEquals("alpha", File(fourth, "a.txt").text())

        // Past the file cap, the newest spill is still in the copy.
        val many = tmp.newFolder("many").apply {
            (1..5).forEach { File(this, "old$it.txt").apply { writeText("o$it"); setLastModified(1_000_000L + it) } }
            File(this, "zz-new.txt").writeText("new")
        }
        val capped = WorkspaceDownloadFolder(many, tmp.newFolder("many-copies"), maxFiles = 3).refresh(root)
        assertTrue(capped.list()!!.toList().toString(), File(capped, "zz-new.txt").isFile)
    }

    @Test
    fun aRewriteAroundTheLinkIsCaughtAfterLinkingAndTheNextCopyIsHisFile() {
        // Wave 7: a command rewrites its copy at the same size and time in the moment between the
        // check and the link, which keeps the file key; the ctime re-read after the link gives it away.
        fun race(rewrittenAt: () -> Long) {
            val source = tmp.newFolder().apply { File(this, "a.txt").writeText("alpha") }
            val ctimes = java.util.concurrent.ConcurrentHashMap<String, Long>()
            var rewrite = false
            val folder = WorkspaceDownloadFolder(
                source, tmp.newFolder(),
                ctimeOf = { path -> ctimes[path.toAbsolutePath().toString()] ?: 0L },
                linker = { target, existing ->
                    if (rewrite) {
                        val copy = existing.toFile()
                        val time = copy.lastModified()
                        copy.setWritable(true)
                        copy.writeText("omega")
                        copy.setLastModified(time)
                        // Left writable: Windows won't unlink a read-only name, which Android's file systems do.
                        ctimes[existing.toAbsolutePath().toString()] = rewrittenAt()
                    }
                    Files.createLink(target, existing)
                },
            )
            folder.refresh(root)
            Thread.sleep(400)
            rewrite = true
            assertEquals("alpha", File(folder.refresh(root), "a.txt").text())
        }
        // The change lands past the link's own moment.
        race { System.currentTimeMillis() + 60_000 }
        // Where a link leaves ctime alone, a change after the copy was done and before the link.
        race { System.currentTimeMillis() - 200 }
    }
}
