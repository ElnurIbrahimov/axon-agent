package me.rerere.rikkahub.data.ai.tools.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 7.5 - a failed download must never clobber the target: writes go through a
 * sibling temp file and only a successful transfer moves into place.
 */
class WriteFileAtomicallyTest {

    private fun tempDir(): File = Files.createTempDirectory("atomic-write-test").toFile()

    @Test
    fun `successful write replaces the target and returns byte count`() {
        val dir = tempDir()
        val target = File(dir, "data.bin")
        target.writeText("old-content")

        val bytes = writeFileAtomically(target) { tmp -> tmp.writeText("new-content-123") }

        assertEquals("new-content-123".toByteArray().size.toLong(), bytes)
        assertEquals("new-content-123", target.readText().replace("\r\n", "\n"))
        assertTrue(
            "no temp litter after success",
            dir.listFiles()!!.none { it.name.endsWith(".tmp") },
        )
    }

    @Test
    fun `failed write leaves a pre-existing target intact`() {
        val dir = tempDir()
        val target = File(dir, "keep.bin")
        target.writeText("precious")

        assertThrows(RuntimeException::class.java) {
            writeFileAtomically(target) { tmp ->
                tmp.writeText("partial")
                throw RuntimeException("transfer died")
            }
        }

        assertEquals("precious", target.readText().replace("\r\n", "\n"))
        assertTrue(
            "no temp litter after failure",
            dir.listFiles()!!.none { it.name.endsWith(".tmp") },
        )
    }

    @Test
    fun `failed write with no prior target leaves nothing behind`() {
        val dir = tempDir()
        val target = File(dir, "absent.bin")

        assertThrows(RuntimeException::class.java) {
            writeFileAtomically(target) { tmp ->
                tmp.writeText("x")
                throw RuntimeException("boom")
            }
        }

        assertFalse("target must not be created", target.exists())
        assertTrue("dir must be empty", dir.listFiles()!!.isEmpty())
    }
}
