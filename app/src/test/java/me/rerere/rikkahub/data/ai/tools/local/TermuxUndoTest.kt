package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.testsupport.HostBash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The Undo button: what a change replaced comes back, unless the file moved on since. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TermuxUndoTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var base: String

    private val run: TermuxScriptRunner = { script, args ->
        val r = HostBash.run(script, "rikkahub", *args.toTypedArray())
        CaptureResult.Success(r.output, "", r.exitCode)
    }

    /** Git Bash's own form of a Windows path, which tar does not read as host:path. */
    private fun posix(path: String) =
        if (path.length > 2 && path[1] == ':') "/" + path[0].lowercaseChar() + path.substring(2) else path

    @Before
    fun setUp() {
        assumeTrue("needs a bash", HostBash.path != null)
        base = HostBash.tempDir()
    }

    @Test
    fun `an edit is put back, and a file changed since is left alone`() = runBlocking {
        val f = File(base, "notes.txt").apply { writeText("original\n") }
        val path = posix(f.absolutePath.replace('\\', '/'))
        val id = TermuxUndo.recordFile(context, path, "original\n".toByteArray(), "edited\n".toByteArray())!!
        f.writeText("edited\n")
        assertEquals(TermuxUndo.Outcome.Restored, TermuxUndo.undo(context, id, run))
        assertEquals("original\n", f.readText(Charsets.UTF_8))

        val again = TermuxUndo.recordFile(context, path, "original\n".toByteArray(), "edited\n".toByteArray())!!
        f.writeText("someone else's change\n")
        assertEquals(TermuxUndo.Outcome.ChangedSince, TermuxUndo.undo(context, again, run))
        assertEquals("someone else's change\n", f.readText(Charsets.UTF_8))
    }

    @Test
    fun `a file the agent created is removed`() = runBlocking {
        val f = File(base, "new.sh").apply { writeText("echo hi\n") }
        val id = TermuxUndo.recordFile(context, posix(f.absolutePath.replace('\\', '/')), null, "echo hi\n".toByteArray())!!
        assertEquals(TermuxUndo.Outcome.Restored, TermuxUndo.undo(context, id, run))
        assertFalse(f.exists())
        assertEquals(TermuxUndo.Outcome.Gone, TermuxUndo.undo(context, id, run))
    }

    @Test
    fun `only plain rm paths are archived`() {
        assertEquals(listOf("/data/data/com.termux/files/home/proj/build", "/tmp/x"), TermuxUndo.rmTargets("cd ~/proj && rm -rf ~/proj/build /tmp/x"))
        assertTrue(TermuxUndo.rmTargets("rm -f *.log").isEmpty())
        assertTrue(TermuxUndo.rmTargets("rm -rf \$BUILD").isEmpty())
        assertTrue("a relative path depends on the chat's folder", TermuxUndo.rmTargets("rm build").isEmpty())
    }

    @Test
    fun `what rm removed comes back`() = runBlocking {
        val dir = File(base, "build").apply { mkdirs() }
        File(dir, "a.o").writeText("object")
        val target = posix(dir.absolutePath.replace('\\', '/'))
        val id = TermuxUndo.recordRm(context, run, listOf(target), archiveDir = posix(base) + "/undo")
        assertNotNull(id)
        dir.deleteRecursively()
        assertEquals(TermuxUndo.Outcome.Restored, TermuxUndo.undo(context, id!!, run))
        assertEquals("object", File(dir, "a.o").readText(Charsets.UTF_8))
    }
}
