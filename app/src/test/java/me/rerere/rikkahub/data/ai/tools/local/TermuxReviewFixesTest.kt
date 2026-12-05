package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.HardlineCommandGuard
import me.rerere.rikkahub.data.ai.tools.ShellApprovalText
import me.rerere.rikkahub.testsupport.HostBash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

/** Findings from the review of the first Termux batch, each pinned by what it broke. */
class TermuxReviewFixesTest {

    @Test
    fun `a long-lined log's tail ends at its real last line`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val log = HostBash.tempDir() + "/build.log"
        // 300 lines of ~500 bytes: the last 120 lines are ~60 KB, over the 48 KB page.
        File(log).writeText((1..300).joinToString("") { "line $it " + "x".repeat(490) + "\n" })

        val out = HostBash.run(TermuxSessionLog.readPathCommand(log, fromLine = 0, maxLines = 121)).output
        val slice = TermuxSessionLog.parseRead(out, fromLine = 0, maxLines = 120)!!

        assertTrue(slice.lines.last().startsWith("line 300 "))
        assertEquals(301 - slice.lines.size, slice.fromLine)
        assertTrue("every line is whole", slice.lines.all { it.endsWith("x".repeat(490)) })
        assertTrue(slice.lines.first().startsWith("line ${slice.fromLine} "))
    }

    @Test
    fun `a forward page cut by the byte cap says more follows`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val log = HostBash.tempDir() + "/build.log"
        File(log).writeText((1..300).joinToString("") { "line $it " + "x".repeat(490) + "\n" })

        val out = HostBash.run(TermuxSessionLog.readPathCommand(log, fromLine = 1, maxLines = 121)).output
        val slice = TermuxSessionLog.parseRead(out, fromLine = 1, maxLines = 120)!!

        assertTrue(slice.hasMore)
        assertTrue("no partial last line", slice.lines.all { it.endsWith("x".repeat(490)) })
    }

    @Test
    fun `the shade never approves a command with a working folder or a background run`() {
        assertFalse(ShellApprovalText.shade("termux_run_command", """{"command":"rm -rf *","working_dir":"/storage/emulated/0"}""")!!.approveInShade)
        assertFalse(ShellApprovalText.shade("termux_run_command", """{"command":"sleep 9","background":true}""")!!.approveInShade)
        assertTrue(ShellApprovalText.shade("termux_run_command", """{"command":"ls"}""")!!.approveInShade)
    }

    @Test
    fun `other shell tools are shown whole and never approved from a one-line surface`() {
        val ssh = ShellApprovalText.body("ssh_exec", """{"host":"h","user":"u","password":"p","command":"uptime","stdin":"x"}""")!!
        assertEquals("u@h", ssh.target)
        assertTrue(ssh.text.startsWith("uptime"))
        assertFalse("the password is not shown", ssh.text.contains("p\n") || ssh.text.endsWith("p"))
        assertEquals("ls", ShellApprovalText.body("shizuku_exec", """{"command":"ls"}""")!!.text)

        for (tool in listOf("shizuku_exec", "ssh_exec", "ssh_exec_saved", "skill_export_to_termux", "termux_read_file", "termux_write_file")) {
            assertFalse(tool, ShellApprovalText.approvableOutsideApp(tool, """{"command":"ls","path":"/sdcard/a"}"""))
        }
        assertTrue(ShellApprovalText.approvableOutsideApp("termux_run_command", """{"command":"ls"}"""))
        assertTrue("other tools keep their rule", ShellApprovalText.approvableOutsideApp("search_web", "{}"))
    }

    @Test
    fun `an rm's arguments end at a newline`() {
        assertNull(HardlineCommandGuard.checkCommand("rm -f out.zip\nzip -qr out.zip src\ncp out.zip /sdcard/Download"))
        assertNull(HardlineCommandGuard.checkCommand("rm -rf build\ncd ~"))
        assertNull(HardlineCommandGuard.checkCommand("rm -f a.log\nls /usr/lib"))
        assertTrue(HardlineCommandGuard.checkCommand("rm -rf build ~") != null)
    }

    @Test
    fun `a command that backgrounds a child can still be stopped`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val base = HostBash.tempDir()
        val r = HostBash.run(TermuxRuns.wrapperScript("r_bg", "M", base), "bash", "-c", "sleep 30 >/dev/null 2>&1 &")
        assertTrue(r.finished)
        assertTrue("the run folder stays while its group lives", File(base, "r_bg/pgid").exists())

        val kill = HostBash.run(TermuxRuns.killScript("r_bg", base))

        assertTrue(kill.output, kill.output.contains("rk_killed"))
        assertFalse(File(base, "r_bg").exists())
    }

    @Test
    fun `a reused process id is not signalled`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val base = HostBash.tempDir()
        // A live process in its own group, recorded with a start time that is not its own.
        val bystander = HostBash.builder(HostBash.command("set -m; sleep 30 & echo \$!; wait")).start()
        val pid = bystander.inputStream.bufferedReader().readLine().trim()
        File(base, "r_old").mkdirs()
        File(base, "r_old/pgid").writeText("$pid\n")
        File(base, "r_old/start").writeText("1\n")

        val kill = HostBash.run(TermuxRuns.killScript("r_old", base))

        assertTrue(kill.output, kill.output.contains("rk_gone"))
        assertFalse("the bystander lives", bystander.waitFor(1, TimeUnit.SECONDS))
        bystander.destroyForcibly()
    }

    @Test
    fun `a linked start-up file is still masked`() {
        val text = "export OPENAI_API_KEY=sk-real\n"
        val home = "/data/data/com.termux/files/home"
        assertTrue(TermuxFiles.maskRcSecretsFor("$home/.bashrc", "$home/dotfiles/bashrc", text).contains("[secret masked]"))
        assertTrue(TermuxFiles.maskRcSecretsFor("$home/notes", "$home/dotfiles/.zshrc", text).contains("[secret masked]"))
        assertEquals(text, TermuxFiles.maskRcSecretsFor("$home/notes.txt", "$home/notes.txt", text))
    }
}
