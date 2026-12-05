package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * termux_read_file read any path without asking, including the phone's shared storage, while
 * Axon's own read_file asks there. Now only reads inside Termux home skip the prompt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class TermuxReadScopeTest {

    @Test
    fun `home and relative paths are inside`() {
        assertTrue(TermuxFiles.insideHome("~/proj/a.py"))
        assertTrue(TermuxFiles.insideHome("notes.txt"))
        assertTrue(TermuxFiles.insideHome("/data/data/com.termux/files/home/x"))
        // What realpath reports: /data/data is a link to /data/user/0.
        assertTrue(TermuxFiles.insideHome("/data/user/0/com.termux/files/home/x"))
    }

    @Test
    fun `shared storage and its Termux links are outside`() {
        assertFalse(TermuxFiles.insideHome("/sdcard/Documents/passwords.txt"))
        assertFalse(TermuxFiles.insideHome("~/storage/shared/Documents/a.txt"))
        assertFalse(TermuxFiles.insideHome("~/storage"))
        assertFalse(TermuxFiles.insideHome("/data/data/com.termux/files/usr/etc/motd"))
    }

    @Test
    fun `dot-dot does not climb out unnoticed`() {
        assertFalse(TermuxFiles.insideHome("~/../usr/etc/passwd"))
        assertFalse(TermuxFiles.insideHome("../../../../sdcard/x"))
        assertEquals("/a/c", TermuxFiles.normalise("/a/./b/../c"))
    }

    @Test
    fun `the read tool asks only outside home`() {
        val tool = termuxReadFileTool(RuntimeEnvironment.getApplication())
        assertFalse(tool.needsApproval(buildJsonObject { put("path", "~/a.txt") }))
        assertTrue(tool.needsApproval(buildJsonObject { put("path", "/sdcard/a.txt") }))
    }

    @Test
    fun `more token files are refused`() {
        listOf(
            "/data/data/com.termux/files/home/.claude/.credentials.json",
            "/data/data/com.termux/files/home/.cache/huggingface/token",
            "/data/data/com.termux/files/home/.codex/auth.json",
            "/data/data/com.termux/files/home/.config/gcloud/application_default_credentials.json",
        ).forEach { assertTrue(it, TermuxFiles.isCredentialPath(it)) }
        assertFalse(TermuxFiles.isCredentialPath("/data/data/com.termux/files/home/proj/token.py"))
    }

    @Test
    fun `secret-named exports in start-up files are masked`() {
        val rc = "alias ll='ls -l'\nexport OPENAI_API_KEY=sk-abc123\nexport PATH=\$PATH:~/bin\nHF_TOKEN=hf_x"
        val masked = TermuxFiles.maskRcSecrets("/data/data/com.termux/files/home/.bashrc", rc)

        assertTrue(masked.contains("export OPENAI_API_KEY=[secret masked]"))
        assertTrue(masked.contains("HF_TOKEN=[secret masked]"))
        assertTrue(masked.contains("export PATH=\$PATH:~/bin"))
        assertFalse(masked.contains("sk-abc123"))
        // Other files are left as they are.
        assertEquals(rc, TermuxFiles.maskRcSecrets("/data/data/com.termux/files/home/notes.txt", rc))
    }

    @Test
    fun `a masked value is never written back`() {
        assertTrue(TermuxFiles.carriesMask("export OPENAI_API_KEY=[secret masked]"))
        assertFalse(TermuxFiles.carriesMask("export OPENAI_API_KEY=sk-real"))
    }
}
