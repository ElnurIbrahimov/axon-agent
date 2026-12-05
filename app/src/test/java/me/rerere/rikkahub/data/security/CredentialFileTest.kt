package me.rerere.rikkahub.data.security

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The Codex, Gemini and Grok sign-in stores treated a file they could not read (a keystore hiccup,
 * a damaged file) as "no accounts", and the next save overwrote it, so every account was lost. They
 * also replaced the file by copying a temp file over it, which a crash could leave half-written.
 */
class CredentialFileTest {

    private fun tempDir(): File = Files.createTempDirectory("credential-file").toFile()

    @Test
    fun `a file that could not be read is set aside, not overwritten`() {
        val dir = tempDir()
        try {
            val file = File(dir, "accounts.bin")
            val original = byteArrayOf(1, 2, 3, 4)
            file.writeBytes(original)
            val credentials = CredentialFile(file)

            val state = credentials.read(decode = { error("bad tag") }, empty = { "empty" })
            assertEquals("empty", state)
            credentials.write(byteArrayOf(9, 9))

            assertArrayEquals(byteArrayOf(9, 9), file.readBytes())
            val kept = dir.listFiles()!!.filter { it.name.startsWith("accounts.bin.unreadable-") }
            assertEquals(1, kept.size)
            assertArrayEquals(original, kept.single().readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a readable file is replaced in place and no temp file is left`() {
        val dir = tempDir()
        try {
            val file = File(dir, "accounts.bin")
            file.writeBytes(byteArrayOf(1))
            val credentials = CredentialFile(file)
            assertEquals(1, credentials.read(decode = { it.size }, empty = { 0 }))

            credentials.write(byteArrayOf(5, 6, 7))

            assertArrayEquals(byteArrayOf(5, 6, 7), file.readBytes())
            assertEquals(listOf("accounts.bin"), dir.listFiles()!!.map { it.name })
            assertFalse(File(dir, "accounts.bin.tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }
}
