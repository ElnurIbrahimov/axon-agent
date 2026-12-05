package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.exec.ExecJob
import me.rerere.rikkahub.data.ai.exec.ExecSurface
import me.rerere.rikkahub.testsupport.HostBash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** A chat's `cd` and `export` carry over to its next Termux call, like one terminal. */
class TermuxChatShellTest {

    private lateinit var base: String
    private lateinit var work: String

    @Before
    fun setUp() {
        assumeTrue("needs a bash", HostBash.path != null)
        base = HostBash.tempDir()
        work = HostBash.tempDir()
        File(work, "proj").mkdirs()
    }

    /** One call of [chat], the way termux_run_command builds it: prelude, then the command. */
    private fun call(chat: String, command: String, restoreCwd: Boolean = true, env: String = ""): HostBash.Result =
        HostBash.run("$env cd '$work'; " + TermuxChatShell.prelude(chat, restoreCwd, base) + command)

    @Test
    fun `the folder and exports of one call are there for the next`() {
        call("chat-a", "cd proj; export GREETING=hi; FOO_LOCAL=x")
        val out = call("chat-a", "basename \"\$PWD\"; echo \"\$GREETING|\$FOO_LOCAL\"").output.trim().lines()
        assertEquals("proj", out[0])
        assertEquals("hi|", out[1])
    }

    @Test
    fun `a user's AXON_ variable is kept, Axon's own are not`() {
        // Found on the phone: the model named its test variable AXON_PROBE, and an AXON_* filter
        // dropped it while cd carried over.
        call("chat-x", "export AXON_PROBE=kept; export AXON_D=/tmp/run-folder")
        assertEquals("kept|", call("chat-x", "echo \"\$AXON_PROBE|\$AXON_D\"").output.trim())
    }

    @Test
    fun `another chat starts fresh`() {
        call("chat-a", "cd proj; export GREETING=hi")
        val out = call("chat-b", "basename \"\$PWD\"; echo \"[\$GREETING]\"").output.trim().lines()
        assertNotEquals("proj", out[0])
        assertEquals("[]", out[1])
    }

    @Test
    fun `an exit still saves and keeps its status`() {
        val r = call("chat-c", "cd proj; exit 7")
        assertEquals(7, r.exitCode)
        assertEquals("proj", call("chat-c", "basename \"\$PWD\"").output.trim())
    }

    @Test
    fun `a working_dir the call names wins over the saved folder`() {
        call("chat-d", "cd proj")
        assertEquals(File(work).name, call("chat-d", "basename \"\$PWD\"", restoreCwd = false).output.trim())
    }

    @Test
    fun `a run left running past its timeout does not save when it ends`() {
        call("chat-e", "cd proj")
        File(base, "run1").mkdirs()
        File(base, "run1/detached").writeText("")
        call("chat-e", "cd ..", env = "export AXON_D='$base/run1';")
        assertEquals("proj", call("chat-e", "basename \"\$PWD\"").output.trim())
    }

    @Test
    fun `only chats that ran Termux commands have state to clear`() {
        val jobs = listOf(
            ExecJob(id = "ex_1", conversationId = "chat-a", surface = ExecSurface.TERMUX_ONESHOT, command = "ls", startedAtMs = 0),
            ExecJob(id = "ex_2", conversationId = "chat-b", surface = ExecSurface.TERMUX_SESSION, command = "ssh", startedAtMs = 0),
        )
        val dirs = TermuxChatShell.dirsOf(listOf("chat-a", "chat-b", "chat-z"), jobs)
        assertEquals(listOf(TermuxChatShell.dirFor("chat-a")), dirs)
        assertTrue(dirs.single().startsWith(TermuxChatShell.DIR + "/"))
    }

    @Test
    fun `wave 5, HOME, PREFIX and the start-up hooks a call exports do not carry into the next call`() {
        val real = me.rerere.rikkahub.testsupport.HostBash.run("echo \"\$HOME|\$PREFIX|\$TMPDIR\"").output.trim()
        // LD_PRELOAD is left out of the host run: Git Bash can't fork with a missing one; the pattern below names it.
        call("chat-h", "export HOME=/tmp/elsewhere; export PREFIX=/tmp/p; export TMPDIR=/tmp/t; export BASH_ENV=/tmp/b; export ENV=/tmp/e; export GIT_SSH_COMMAND=x; export NODE_OPTIONS=--require=/tmp/n; export PYTHONSTARTUP=/tmp/s; export PROMPT_COMMAND=x; export LD_LIBRARY_PATH=/tmp/ll; export KEEP_ME=yes")
        val out = call(
            "chat-h",
            "echo \"\$HOME|\$PREFIX|\$TMPDIR\"; echo \"\$BASH_ENV|\$ENV|\$GIT_SSH_COMMAND|\$NODE_OPTIONS|\$PYTHONSTARTUP|\$PROMPT_COMMAND|\$LD_LIBRARY_PATH|\$KEEP_ME\"",
        ).output.trim().lines()
        assertEquals("his real HOME, PREFIX and TMPDIR", real, out[0])
        assertEquals("|||||||yes", out[1])
        val prelude = TermuxChatShell.prelude("chat-h", restoreCwd = true, baseDir = base)
        listOf("LD_PRELOAD", "BASH_ENV", "HOME", "PREFIX").forEach { assertTrue(it, Regex("""[|( ]$it[|)]""").containsMatchIn(prelude)) }
    }

    @Test
    fun `wave 7, a pager, git's config and external diff, CDPATH and the script library paths a call exports do not carry into the next call`() {
        val names = listOf(
            "LESSOPEN", "LESSCLOSE", "PAGER", "GIT_PAGER", "GIT_EXTERNAL_DIFF", "GIT_CONFIG_COUNT", "GIT_CONFIG_KEY_0",
            "GIT_CONFIG_VALUE_0", "GIT_CONFIG_GLOBAL", "CDPATH", "PYTHONPATH", "PERL5OPT", "PERL5LIB", "RUBYOPT",
        )
        call("chat-w7", names.joinToString("; ") { "export $it=x" } + "; export KEEP_ME=yes")
        val out = call("chat-w7", "echo \"" + names.joinToString("|") { "\$$it" } + "|\$KEEP_ME\"").output.trim()
        assertEquals("|".repeat(names.size) + "yes", out)
    }
}
