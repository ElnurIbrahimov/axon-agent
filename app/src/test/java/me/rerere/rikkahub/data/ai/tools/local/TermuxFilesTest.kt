package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import me.rerere.rikkahub.testsupport.HostBash
import org.junit.Test

class TermuxFilesTest {

    @Test
    fun `paths resolve against Termux home`() {
        assertEquals("$TERMUX_HOME/notes.md", TermuxFiles.resolve("~/notes.md"))
        assertEquals("$TERMUX_HOME/proj/a.txt", TermuxFiles.resolve("proj/a.txt"))
        assertEquals("/sdcard/x.txt", TermuxFiles.resolve("/sdcard/x.txt"))
        assertEquals(TERMUX_HOME, TermuxFiles.resolve("~"))
    }

    @Test
    fun `keys and credential stores are refused, ordinary files are not`() {
        listOf(
            "$TERMUX_HOME/.ssh/id_ed25519", "$TERMUX_HOME/.ssh/config", "$TERMUX_HOME/proj/.env",
            "$TERMUX_HOME/proj/.env.local", "$TERMUX_HOME/certs/server.pem", "$TERMUX_HOME/.git-credentials",
            "$TERMUX_HOME/.config/gh/hosts.yml", "$TERMUX_HOME/.aws/config", "$TERMUX_HOME/release.keystore",
        ).forEach { assertTrue(it, TermuxFiles.isCredentialPath(it)) }
        listOf(
            "$TERMUX_HOME/notes.md", "$TERMUX_HOME/proj/environment.txt", "$TERMUX_HOME/proj/src/key_handler.py",
        ).forEach { assertFalse(it, TermuxFiles.isCredentialPath(it)) }
    }

    @Test
    fun `shell histories and common credential files are refused too`() {
        listOf(
            "$TERMUX_HOME/.bash_history", "$TERMUX_HOME/.zsh_history", "$TERMUX_HOME/.python_history",
            "$TERMUX_HOME/.config/rclone/rclone.conf", "$TERMUX_HOME/.cargo/credentials.toml",
            "$TERMUX_HOME/.pgpass", "$TERMUX_HOME/.vault-token", "$TERMUX_HOME/.s3cfg",
        ).forEach { assertTrue(it, TermuxFiles.isCredentialPath(it)) }
    }

    @Test
    fun `a harmless name that resolves into a key store is refused`() {
        // termux_read_file needs no approval and judged only the name it was given, so a
        // symlink called notes.txt pointing at ~/.ssh/id_ed25519 read the key.
        val viaLink = "rk_real=$TERMUX_HOME/.ssh/id_ed25519\nrk_total=1\nrk_size=10\n" +
            Base64.getEncoder().encodeToString("secret".toByteArray())
        assertTrue(TermuxFiles.readsCredential(viaLink))
        assertEquals("secret", TermuxFiles.parseRead(viaLink).getOrThrow().text)

        val plain = "rk_real=$TERMUX_HOME/notes.md\nrk_size=2\n"
        assertFalse(TermuxFiles.readsCredential(plain))
    }

    @Test
    fun `large content is split into argument-sized chunks that decode back`() {
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        val chunks = TermuxFiles.encodeChunks(bytes)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 96_000 })
        assertTrue(Base64.getDecoder().decode(chunks.joinToString("")).contentEquals(bytes))
    }

    @Test
    fun `a read page parses, errors surface and binary is refused`() {
        val text = "line one\nline \$two 'quoted'\n"
        val ok = TermuxFiles.parseRead("rk_total=40\nrk_size=900\n" + Base64.getEncoder().encodeToString(text.toByteArray()))
        assertEquals(40, ok.getOrThrow().totalLines)
        assertEquals(text, ok.getOrThrow().text)
        assertEquals("not_found", TermuxFiles.parseRead("rk_err=not_found").exceptionOrNull()?.message)
        val nul = Base64.getEncoder().encodeToString(byteArrayOf(0x50, 0x00, 0x51))
        assertEquals("binary_file", TermuxFiles.parseRead("rk_total=1\nrk_size=3\n$nul").exceptionOrNull()?.message)
    }

    @Test
    fun `an edit needs exactly one match unless replace_all`() {
        val src = "a = 1\nb = 1\n"
        assertEquals(
            TermuxFiles.EditOutcome.Edited("a = 2\nb = 1\n", 1),
            TermuxFiles.applyEdit(src, "a = 1", "a = 2", replaceAll = false),
        )
        assertEquals(TermuxFiles.EditOutcome.Refused("old_text_not_found"), TermuxFiles.applyEdit(src, "c", "d", false))
        assertEquals(TermuxFiles.EditOutcome.Refused("old_text_matches_2"), TermuxFiles.applyEdit(src, "= 1", "= 3", false))
        assertEquals(
            TermuxFiles.EditOutcome.Edited("a = 3\nb = 3\n", 2),
            TermuxFiles.applyEdit(src, "= 1", "= 3", replaceAll = true),
        )
    }

    @Test
    fun `writing asks per chat and nothing runs unattended`() {
        listOf("termux_write_file", "termux_edit_file").forEach {
            assertTrue(it, it in ToolApprovalDefaults.ALWAYS_ASK)
            assertTrue(it, it in ToolApprovalDefaults.CHAT_SCOPE_ONLY)
            assertFalse(it, ToolApprovalDefaults.allowsAlwaysAllow(it))
        }
        listOf("termux_read_file", "termux_write_file", "termux_edit_file").forEach {
            assertFalse(it, ToolApprovalDefaults.allowedUnattended(it))
        }
        assertFalse("reading does not prompt", "termux_read_file" in ToolApprovalDefaults.ALWAYS_ASK)
    }

    // The scripts themselves, run by a real bash where one is available (Linux CI, a dev box).

    // The scripts themselves, run by a real bash (HostBash: /bin/bash, or Git Bash on Windows).

    /** What runCommandCapture returns for a script: Termux runs `bash -c script rikkahub args...`. */
    private val hostRunner: TermuxScriptRunner = { script, args ->
        val r = HostBash.run(script, "rikkahub", *args.toTypedArray())
        CaptureResult.Success(r.output, "", r.exitCode)
    }

    private fun run(script: String, args: List<String>): String = HostBash.run(script, "rikkahub", *args.toTypedArray()).output

    @Test
    fun `the scripts write, page and read a file byte for byte`() = kotlinx.coroutines.runBlocking {
        assumeTrue("needs a bash", HostBash.path != null)
        val dir = HostBash.tempDir()
        val file = File(dir, "nested/dir/f.txt")
        val path = "$dir/nested/dir/f.txt"
        val content = (1..50).joinToString("\n") { "line $it with 'quotes' \$HOME \\back \"dq\"" } + "\n"

        val wrote = writeTermuxBytes(hostRunner, path, content.toByteArray(), append = false)
        assertTrue(wrote.toString(), wrote is FileTransfer.Written)
        assertEquals(content, file.readText(Charsets.UTF_8))

        val page = TermuxFiles.parseRead(run(TermuxFiles.READ_SCRIPT, listOf(path, "11", "5", "48000"))).getOrThrow()
        assertEquals(50, page.totalLines)
        assertEquals((11..15).joinToString("") { "line $it with 'quotes' \$HOME \\back \"dq\"\n" }, page.text)

        val read = readTermuxBytes(hostRunner, path, 512_000) as FileTransfer.Read
        assertEquals(content, read.bytes.toString(Charsets.UTF_8))

        writeTermuxBytes(hostRunner, path, "tail\n".toByteArray(), append = true)
        assertEquals(content + "tail\n", file.readText(Charsets.UTF_8))
        assertFalse("no temp file left behind", File("$path.rk_tmp").exists())
    }

    @Test
    fun `a file larger than one result moves whole in checked pieces`() = kotlinx.coroutines.runBlocking {
        assumeTrue("needs a bash", HostBash.path != null)
        val path = HostBash.tempDir() + "/big.txt"
        // ~200 KB: one whole-file result was cut from the front past about 75 KB.
        val content = (1..4_000).joinToString("") { "row $it: ${"x".repeat(40)}\n" }.toByteArray()

        assertTrue(writeTermuxBytes(hostRunner, path, content, append = false) is FileTransfer.Written)
        val read = readTermuxBytes(hostRunner, path, 512_000) as FileTransfer.Read

        assertTrue(read.bytes.contentEquals(content))
    }

    @Test
    fun `a piece Termux cut short is refused, not decoded into garbage`() = kotlinx.coroutines.runBlocking {
        assumeTrue("needs a bash", HostBash.path != null)
        val path = HostBash.tempDir() + "/f.txt"
        File(path).writeText("y".repeat(100_000))
        // Termux keeps the END of a stream it cuts; here it drops the first 10 characters.
        val cutting: TermuxScriptRunner = { script, args ->
            val out = HostBash.run(script, "rikkahub", *args.toTypedArray()).output
            if (script == TermuxFiles.CHUNK_SCRIPT) CaptureResult.Success(out.drop(10), "", 0, stdoutDropped = 10)
            else CaptureResult.Success(out, "", 0)
        }

        val read = readTermuxBytes(cutting, path, 512_000)

        assertEquals("transfer_damaged", (read as FileTransfer.Failed).error)
    }

    @Test
    fun `a write keeps the target's mode and goes through a link`() = kotlinx.coroutines.runBlocking {
        assumeTrue("needs a bash", HostBash.path != null)
        val dir = HostBash.tempDir()
        run("printf 'echo old\\n' > \"\$1/run.sh\"; chmod 755 \"\$1/run.sh\"; ln -s \"\$1/real.conf\" \"\$1/link.conf\"; echo a > \"\$1/real.conf\"", listOf(dir))
        val execBits = run("[ -x \"\$1/run.sh\" ] && echo yes", listOf(dir)).contains("yes")
        val realLink = run("[ -L \"\$1/link.conf\" ] && echo yes", listOf(dir)).contains("yes")

        writeTermuxBytes(hostRunner, "$dir/run.sh", "echo new\n".toByteArray(), append = false)
        writeTermuxBytes(hostRunner, "$dir/link.conf", "b\n".toByteArray(), append = false)

        // A host without exec bits or symlinks (Windows without developer mode) cannot show either.
        if (execBits) assertTrue("an edited script stays executable", run("[ -x \"\$1/run.sh\" ] && echo yes", listOf(dir)).contains("yes"))
        if (realLink) {
            assertTrue("the link is still a link", run("[ -L \"\$1/link.conf\" ] && echo yes", listOf(dir)).contains("yes"))
            assertEquals("b\n", File(dir, "real.conf").readText(Charsets.UTF_8))
        }
        assertEquals("echo new\n", File(dir, "run.sh").readText(Charsets.UTF_8))
    }

    @Test
    fun `a write whose real target is a key store is refused and leaves nothing behind`() = kotlinx.coroutines.runBlocking {
        assumeTrue("needs a bash", HostBash.path != null)
        val dir = HostBash.tempDir()
        val result = writeTermuxBytes(hostRunner, "$dir/x.txt", "k".toByteArray(), append = false, refuse = { true })
        assertEquals("credential_path_refused", (result as FileTransfer.Failed).error)
        assertFalse(File("$dir/x.txt").exists())
        assertFalse(File("$dir/x.txt.rk_tmp").exists())
    }

    @Test
    fun `a page cut mid-line stops at the last whole line`() {
        val raw = "aaaa\nbbbb\ncccc".toByteArray()
        val (page, cut) = TermuxFiles.pageOf(raw, capBytes = 12)
        assertEquals("aaaa\nbbbb\n", page.toString(Charsets.UTF_8))
        assertFalse(cut)
        val (one, oneCut) = TermuxFiles.pageOf("x".repeat(30).toByteArray(), capBytes = 10)
        assertEquals(10, one.size)
        assertTrue("a single over-long line says it was cut", oneCut)
    }

    @Test
    fun `wave 1, B4, a link that leads into his shared storage is refused unless the path asked for storage`() {
        val viaTmp = "/data/data/com.termux/files/usr/tmp/s/Documents/passwords.txt"
        val out = "rk_real=/storage/emulated/0/Documents/passwords.txt\nrk_total=1\nrk_size=6\n" +
            Base64.getEncoder().encodeToString("secret".toByteArray())
        assertEquals("resolves_into_shared_storage", TermuxFiles.storageRefusal(viaTmp, out))
        assertEquals("resolves_into_shared_storage", TermuxFiles.storageRefusal("~/notes.txt", "rk_real=/sdcard/DCIM/x\nrk_total=1\n"))
        // No real path reported for content that was read: unknown counts as his storage.
        assertEquals("resolves_into_shared_storage", TermuxFiles.storageRefusal("~/notes.txt", "rk_real=\nrk_total=1\n"))
        // A path he was asked about as storage already asked: it reads.
        assertEquals(null, TermuxFiles.storageRefusal("~/storage/shared/Documents/a.txt", "rk_real=/storage/emulated/0/Documents/a.txt\nrk_total=1\n"))
        assertEquals(null, TermuxFiles.storageRefusal("~/notes.txt", "rk_real=/data/data/com.termux/files/home/notes.txt\nrk_total=1\n"))
        // Nothing was read (not found): the file's own error stands.
        assertEquals(null, TermuxFiles.storageRefusal("~/gone.txt", "rk_err=not_found\n"))
    }

    @Test
    fun `wave 1, B4, the read, stat and chunk scripts read through the real path`() = kotlinx.coroutines.runBlocking {
        listOf(TermuxFiles.READ_SCRIPT, TermuxFiles.STAT_SCRIPT).forEach { script ->
            assertTrue(script, script.contains("r=\$(realpath"))
            assertFalse("nothing is read through the name it was given: $script", Regex("""(awk|wc -c <|sed -n [^|]*|sha256sum <) "\${'$'}f"""").containsMatchIn(script))
        }
        assumeTrue("needs a bash", HostBash.path != null)
        val dir = HostBash.tempDir()
        run("mkdir -p \"\$1/real\"; printf 'one\ntwo\n' > \"\$1/real/f.txt\"; ln -s \"\$1/real\" \"\$1/s\"", listOf(dir))
        val linked = run("[ -L \"\$1/s\" ] && echo yes", listOf(dir)).contains("yes")
        val out = run(TermuxFiles.READ_SCRIPT, listOf("$dir/s/f.txt", "1", "10", "48000"))
        assertEquals("one\ntwo\n", TermuxFiles.parseRead(out).getOrThrow().text)
        if (linked) assertTrue(out, TermuxFiles.headerOf(out)["rk_real"].orEmpty().endsWith("/real/f.txt"))
        val read = readTermuxBytes(hostRunner, "$dir/s/f.txt", 512_000) as FileTransfer.Read
        assertEquals("one\ntwo\n", read.bytes.toString(Charsets.UTF_8))
        if (linked) assertTrue(read.realPath, read.realPath.endsWith("/real/f.txt"))
    }

    @Test
    fun `wave 3, N1, a write whose real path is a start-up file is refused unless the path asked for one`() {
        val home = "/data/user/0/com.termux/files/home"
        assertEquals("resolves_into_startup_file", TermuxFiles.startupRefusal("~/proj/notes.txt", "$home/.bash_login"))
        assertEquals("resolves_into_startup_file", TermuxFiles.startupRefusal("/data/data/com.termux/files/usr/tmp/x", "/data/data/com.termux/files/usr/etc/ssh/ssh_config"))
        assertEquals("resolves_into_startup_file", TermuxFiles.startupRefusal("~/notes.txt", ""))
        // One that named the start-up file asked with a hold already.
        assertEquals(null, TermuxFiles.startupRefusal("~/.bash_login", "$home/.bash_login"))
        assertEquals(null, TermuxFiles.startupRefusal("~/proj/notes.txt", "$home/proj/notes.txt"))
    }

    @Test
    fun `wave 3, B4 minor, a refused write leaves no folder or temp file behind`() = kotlinx.coroutines.runBlocking {
        assumeTrue("needs a bash", HostBash.path != null)
        val dir = HostBash.tempDir()
        val result = writeTermuxBytes(hostRunner, "$dir/new/sub/x.txt", "k".toByteArray(), append = false, refuseWith = { "resolves_into_shared_storage" })
        assertEquals("resolves_into_shared_storage", (result as FileTransfer.Failed).error)
        assertFalse("no folder made for a refused write", File("$dir/new").exists())
    }
}
