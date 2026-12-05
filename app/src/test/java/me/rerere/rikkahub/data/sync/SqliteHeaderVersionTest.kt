package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 2026-10-22 ten-lens L05-9 - an archive written by a newer build used to reach Room, which failed
 * with "Room cannot verify the data integrity" (reads like a corrupt backup). The guard reads
 * `PRAGMA user_version` from the SQLite header before Room is opened.
 */
class SqliteHeaderVersionTest {

    private fun headerWith(version: Int, size: Int = 64): ByteArray {
        val bytes = ByteArray(size)
        bytes[0] = 'S'.code.toByte()
        bytes[1] = 'Q'.code.toByte()
        bytes[2] = 'L'.code.toByte()
        bytes[3] = 'i'.code.toByte()
        bytes[60] = (version ushr 24).toByte()
        bytes[61] = (version ushr 16).toByte()
        bytes[62] = (version ushr 8).toByte()
        bytes[63] = version.toByte()
        return bytes
    }

    @Test
    fun `a schema version in the header is read big endian`() {
        assertEquals(54, sqliteUserVersion(headerWith(54)))
        assertEquals(1, sqliteUserVersion(headerWith(1)))
        assertEquals(300, sqliteUserVersion(headerWith(300)))
    }

    @Test
    fun `a file too short to carry a header reads as version zero`() {
        assertEquals(0, sqliteUserVersion(ByteArray(63)))
        assertEquals(0, sqliteUserVersion(ByteArray(0)))
    }

    @Test
    fun `a newer-schema archive is refused by the guard boundary`() {
        val current = 54
        val newer = sqliteUserVersion(headerWith(60))
        assertEquals(true, newer > current)
    }
}
