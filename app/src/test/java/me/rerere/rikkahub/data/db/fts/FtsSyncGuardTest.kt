package me.rerere.rikkahub.data.db.fts

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Full-protocol round - the crash-safe FTS sync bookkeeping. The seam-level file logic is
 * pinned here (the boot heal itself runs through AxonApp + the repository).
 */
class FtsSyncGuardTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val idA = "0195e2a1-0000-7000-8000-000000000001"
    private val idB = "0195e2a1-0000-7000-8000-000000000002"

    private fun file(): File = File(tmp.root, "fts-sync-pending.txt")

    @Test
    fun `mark then clear round-trips to an empty state`() {
        val f = file()
        FtsSyncGuard.markPending(f, idA)
        assertEquals(listOf(idA), FtsSyncGuard.pendingIds(f))
        FtsSyncGuard.clearPending(f, idA)
        assertTrue(FtsSyncGuard.pendingIds(f).isEmpty())
        assertFalse("last clear removes the file", f.exists())
    }

    @Test
    fun `marking the same id twice does not duplicate it`() {
        val f = file()
        FtsSyncGuard.markPending(f, idA)
        FtsSyncGuard.markPending(f, idA)
        assertEquals(listOf(idA), FtsSyncGuard.pendingIds(f))
    }

    @Test
    fun `multiple ids survive and clear independently`() {
        val f = file()
        FtsSyncGuard.markPending(f, idA)
        FtsSyncGuard.markPending(f, idB)
        FtsSyncGuard.clearPending(f, idA)
        assertEquals(listOf(idB), FtsSyncGuard.pendingIds(f))
        FtsSyncGuard.clearPending(f, idB)
        assertTrue(FtsSyncGuard.pendingIds(f).isEmpty())
    }

    @Test
    fun `malformed lines are ignored instead of replayed`() {
        val f = file()
        f.writeText("not-a-uuid\n$idA\n\n  $idB  \n")
        assertEquals(listOf(idA, idB), FtsSyncGuard.pendingIds(f))
    }

    @Test
    fun `a missing file reads as nothing pending`() {
        assertTrue(FtsSyncGuard.pendingIds(file()).isEmpty())
    }
}
