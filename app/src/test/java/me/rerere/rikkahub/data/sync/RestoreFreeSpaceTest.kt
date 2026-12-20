package me.rerere.rikkahub.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Restore unpacked an archive (up to 2 GiB) into app storage without looking at free space: a large
 * archive on a nearly full phone filled the storage mid-restore, where the app's own database
 * writes then fail too. It now refuses up front, with the sizes in the message.
 */
class RestoreFreeSpaceTest {

    private val mib = 1024L * 1024

    @Test
    fun `an archive that does not fit with room to spare is refused before unpacking`() {
        val message = restoreSpaceShortfall(neededBytes = 900 * mib, usableBytes = 920 * mib)
        assertNotNull(message)
        assertTrue(message!!, message.contains("free"))
    }

    @Test
    fun `an archive that fits is unpacked`() {
        assertNull(restoreSpaceShortfall(neededBytes = 100 * mib, usableBytes = 2048 * mib))
    }

    @Test
    fun `what the first check lets through the unpack has room for`() {
        // A 128 MB margin here let 300 MB through with 700 MB free, and the unpack, which keeps
        // 512 MB for the app, then stopped halfway for space.
        assertNotNull(restoreSpaceShortfall(neededBytes = 300 * mib, usableBytes = 700 * mib))
        for (usable in listOf(100L, 600L, 700L, 820L, 1_500L, 3_000L).map { it * mib }) {
            for (needed in listOf(1L, 100L, 300L, 900L, 2_000L).map { it * mib }) {
                val passes = restoreSpaceShortfall(needed, usable) == null
                val room = BackupSizeLimits.forFreeSpace(usable).diskBytes
                assertEquals("$needed of $usable", needed <= room, passes)
            }
        }
    }

    @Test
    fun `the refusal counts the room the app keeps free`() {
        // 300 MB to unpack with 600 MB free reads as if it fit, unless the 512 MB kept free is named.
        val message = restoreSpaceShortfall(neededBytes = 300 * mib, usableBytes = 600 * mib)!!
        assertTrue(message, message.contains("300 MB to unpack plus 512 MB kept free for the app; 600 MB free"))
    }

    @Test
    fun `a credential snapshot past the free room says there is no room, not that the archive is too big`() {
        val failure = runCatching {
            sealPortableEntry(java.io.ByteArrayInputStream(ByteArray(100)), maxBytes = 10, limitMessage = NOT_ENOUGH_SPACE) { it }
        }.exceptionOrNull()
        assertEquals(NOT_ENOUGH_SPACE, failure?.message)
    }
}
