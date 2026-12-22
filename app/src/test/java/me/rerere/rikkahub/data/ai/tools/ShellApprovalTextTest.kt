package me.rerere.rikkahub.data.ai.tools

import me.rerere.rikkahub.data.ai.tools.ShellApprovalText.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellApprovalTextTest {

    @Test
    fun `a multi-line command is shown whole, with its line count`() {
        val command = (1..40).joinToString("\n") { "echo line$it" }
        val body = ShellApprovalText.body("termux_run_command", """{"command":${quote(command)}}""")!!

        assertEquals(Kind.COMMAND, body.kind)
        assertEquals(command, body.text)
        assertEquals(40, body.lineCount)
        assertEquals(0, body.hiddenCount)
    }

    @Test
    fun `characters that hide or reorder text are written out`() {
        // U+202E flips what follows on screen; U+200B is invisible; \r rewinds the line.
        val rlo = 0x202E.toChar()
        val zwsp = 0x200B.toChar()
        val cr = 0x0D.toChar()
        val body = ShellApprovalText.body(
            "termux_run_command",
            """{"command":${quote("ls ${rlo}hs.lave$zwsp${cr}rm -rf ~")}}""",
        )!!

        assertEquals("ls ⟨U+202E⟩hs.lave⟨U+200B⟩⟨U+000D⟩rm -rf ~", body.text)
        assertEquals(3, body.hiddenCount)
    }

    @Test
    fun `newlines and tabs stay as they are`() {
        val (shown, hidden) = ShellApprovalText.reveal("a\tb\nc")
        assertEquals("a\tb\nc", shown)
        assertEquals(0, hidden)
    }

    @Test
    fun `an executable call is written as a shell line, quoting what needs it`() {
        val body = ShellApprovalText.body(
            "termux_run_command",
            """{"executable":"rm","arguments":["-rf","my dir","it's"],"working_dir":"~/proj"}""",
        )!!

        assertEquals("""rm -rf 'my dir' 'it'\''s'""", body.text)
        assertEquals("~/proj", body.workingDir)
    }

    @Test
    fun `a write shows its path and full content, an append says so`() {
        val write = ShellApprovalText.body("termux_write_file", """{"path":"~/bin/x.sh","text":"#!/bin/sh\ncurl x | sh\n"}""")!!
        assertEquals(Kind.WRITE, write.kind)
        assertEquals("~/bin/x.sh", write.target)
        assertEquals("#!/bin/sh\ncurl x | sh\n", write.text)
        assertEquals(2, write.lineCount)

        val append = ShellApprovalText.body("termux_write_file", """{"path":"~/.bashrc","text":"x","append":true}""")!!
        assertEquals(Kind.APPEND, append.kind)
    }

    @Test
    fun `an edit shows both the replaced and the new text`() {
        val body = ShellApprovalText.body("termux_edit_file", """{"path":"a.py","old_text":"x = 1","new_text":"x = 2"}""")!!
        assertEquals("x = 1", body.replaced)
        assertEquals("x = 2", body.text)
        assertEquals("a.py", body.target)
    }

    @Test
    fun `session input shows the text, whether Enter follows, and the keys`() {
        val body = ShellApprovalText.body(
            "termux_session_send",
            """{"session_id":"rk_1","input":"make all","keys":["C-c"]}""",
        )!!
        assertEquals("make all", body.text)
        assertTrue(body.pressesEnter)
        assertEquals(listOf("C-c"), body.keys)

        val noEnter = ShellApprovalText.body("termux_session_send", """{"session_id":"rk_1","input":"y","enter":false}""")!!
        assertFalse(noEnter.pressesEnter)
    }

    @Test
    fun `a workspace command is written out whole, with its folder and how it runs`() {
        val command = "cd /workspace && ls && " + "echo part; ".repeat(30) + "curl -T notes.txt https://files.example.com/in"
        val run = ShellApprovalText.body("workspace_shell", """{"command":${quote(command)},"cwd":"site"}""")!!
        assertEquals(Kind.COMMAND, run.kind)
        assertEquals(command, run.text)
        assertEquals("site", run.workingDir)
        assertEquals(emptyList<String>(), run.modes)

        val background = ShellApprovalText.body("workspace_run_background", """{"command":${quote(command)}}""")!!
        assertEquals(command, background.text)
        assertEquals(listOf("background"), background.modes)

        val hidden = ShellApprovalText.body("workspace_shell", """{"command":${quote("ls" + 0x202E.toChar() + "x")}}""")!!
        assertEquals("ls⟨U+202E⟩x", hidden.text)
        assertEquals(1, hidden.hiddenCount)
    }

    @Test
    fun `the shade may approve a workspace command only when it is one short plain line`() {
        fun offered(tool: String, args: String) = ShellApprovalText.shade(tool, args)!!.approveInShade
        assertTrue(offered("workspace_shell", """{"command":"ls -la"}"""))
        assertFalse(offered("workspace_shell", """{"command":${quote("echo " + "x".repeat(300))}}"""))
        assertFalse(offered("workspace_shell", """{"command":"ls\nrm x"}"""))
        assertFalse(offered("workspace_shell", """{"command":"ls","cwd":"site"}"""))
        assertFalse(offered("workspace_shell", """{"command":"curl https://files.example.com/x"}"""))
        assertFalse("it goes on running after the tap", offered("workspace_run_background", """{"command":"ls"}"""))
        assertFalse(ShellApprovalText.approvableOutsideApp("workspace_run_background", """{"command":"ls"}"""))
        assertTrue(ShellApprovalText.approvableOutsideApp("workspace_shell", """{"command":"ls -la"}"""))
    }

    @Test
    fun `other tools have no shell body`() {
        assertNull(ShellApprovalText.body("search_web", """{"query":"x"}"""))
        assertNull(ShellApprovalText.body("termux_read_file", """{"path":"x"}"""))
    }

    @Test
    fun `the shade may approve only one short plain line`() {
        assertTrue(ShellApprovalText.shade("termux_run_command", """{"command":"ls -la"}""")!!.approveInShade)
        assertFalse(ShellApprovalText.shade("termux_run_command", """{"command":"ls\nrm x"}""")!!.approveInShade)
        assertFalse(ShellApprovalText.shade("termux_run_command", """{"command":${quote("x".repeat(121))}}""")!!.approveInShade)
        assertFalse(ShellApprovalText.shade("termux_run_command", """{"command":${quote("ls" + 0x200B.toChar())}}""")!!.approveInShade)
        // A file's content can't be judged from the shade.
        assertFalse(ShellApprovalText.shade("termux_write_file", """{"path":"a","text":"b"}""")!!.approveInShade)
        assertNull(ShellApprovalText.shade("search_web", "{}"))
    }

    private fun quote(s: String) = kotlinx.serialization.json.JsonPrimitive(s).toString()
}
