package me.rerere.llamacpp

import me.rerere.llamacpp.PromptCheckpoints.Checkpoint
import me.rerere.llamacpp.PromptCheckpoints.Reuse
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptCheckpointsTest {

    private val mib = 1024L * 1024

    /** A recurrent state saved after [nTokens]: it holds only the point it reached. */
    private fun recurrent(nTokens: Int, bytes: Long = mib) = Checkpoint(nTokens, nTokens - 1, nTokens - 1, bytes)

    /** A 512-token window's cells saved after [nTokens], as native code records them: from the
     *  window's start, or from where the cache started when that was later ([posMin]). */
    private fun window(nTokens: Int, posMin: Int = maxOf(0, nTokens - 512), bytes: Long = mib) =
        Checkpoint(nTokens, posMin, nTokens - 1, bytes)

    /** Spark-X2.6's: 512 window cells of 27 layers, 4 KV heads of 256 for K and V, f16. */
    private val sparkCheckpointBytes = 512L * 27 * 4 * (256 + 256) * 2

    // reuse: the cache as it is -----------------------------------------------------------

    @Test
    fun `a cache that holds the shared prefix is used as it is`() {
        assertEquals(Reuse(100, -1, emptyList()), PromptCheckpoints.reuse(100, 150, nSwa = 0, livePosMin = 0, checkpoints = emptyList()))
    }

    @Test
    fun `a prompt the cache holds whole reads its last token again`() {
        // The sampler needs logits from this generation's own decode.
        assertEquals(149, PromptCheckpoints.reuse(150, 150, 0, 0, emptyList()).nPast)
    }

    @Test
    fun `a single-token prompt the cache holds whole is read again`() {
        assertEquals(Reuse(0, -1, emptyList()), PromptCheckpoints.reuse(1, 1, 0, 0, emptyList()))
    }

    @Test
    fun `nothing shared reuses nothing and drops every checkpoint`() {
        assertEquals(Reuse(0, -1, listOf(false)), PromptCheckpoints.reuse(0, 150, 0, 0, listOf(recurrent(50))))
    }

    @Test
    fun `an empty cache is never used as it is`() {
        // cachedTokens claiming tokens the cache does not hold must not be read on from.
        assertEquals(Reuse(0, -1, emptyList()), PromptCheckpoints.reuse(50, 80, 0, livePosMin = -1, checkpoints = emptyList()))
    }

    // reuse: a recurrent state -------------------------------------------------------------

    @Test
    fun `a recurrent state that ran past the shared prefix restarts from the newest checkpoint at or before it`() {
        // 250 prompt tokens and a 50-token reply in the cache; the follow-up shares 248 of them, so
        // the state, at 299, is past what it shares.
        val checkpoints = listOf(recurrent(100), recurrent(200), recurrent(246))
        val reuse = PromptCheckpoints.reuse(nPrefix = 248, nPrompt = 320, nSwa = 0, livePosMin = 299, checkpoints = checkpoints)
        assertEquals(Reuse(246, 2, listOf(true, true, true)), reuse)
    }

    @Test
    fun `a recurrent state that ends where the prompt goes on is used as it is`() {
        // A Stop between two slices: the state is at 23, the same prompt goes on from 24.
        assertEquals(Reuse(24, -1, emptyList()), PromptCheckpoints.reuse(24, 200, 0, livePosMin = 23, checkpoints = emptyList()))
    }

    @Test
    fun `a regenerated reply on a recurrent state restarts four tokens before the prompt's end`() {
        val reuse = PromptCheckpoints.reuse(nPrefix = 250, nPrompt = 250, nSwa = 0, livePosMin = 299, checkpoints = listOf(recurrent(246)))
        assertEquals(Reuse(246, 0, listOf(true)), reuse)
    }

    @Test
    fun `a recurrent checkpoint at the end of a prompt kept whole is not used`() {
        // Its last token must be read again for the logits, and a recurrent state cannot step back.
        // Reading on from 200 rewrites what it holds, so it goes.
        val reuse = PromptCheckpoints.reuse(250, 250, 0, 299, listOf(recurrent(200), recurrent(250)))
        assertEquals(Reuse(200, 0, listOf(true, false)), reuse)
    }

    @Test
    fun `a recurrent checkpoint one token past the shared prefix is never used`() {
        // An edit that changes the token right after 223: the state after 224 has taken in a token
        // the prompt does not share. The one after 220 serves instead, or nothing does.
        val checkpoints = listOf(recurrent(179), recurrent(220), recurrent(224))
        assertEquals(Reuse(220, 1, listOf(true, true, false)), PromptCheckpoints.reuse(223, 240, 0, 257, checkpoints))
        assertEquals(Reuse(0, -1, listOf(false)), PromptCheckpoints.reuse(223, 240, 0, 257, listOf(recurrent(224))))
        // Whatever start was recorded for it.
        val misrecorded = Checkpoint(224, posMin = 100, posMax = 223)
        assertEquals(Reuse(0, -1, listOf(false)), PromptCheckpoints.reuse(223, 240, 0, 257, listOf(misrecorded)))
    }

    @Test
    fun `a checkpoint past the shared prefix is not used and is dropped`() {
        val checkpoints = listOf(recurrent(200), recurrent(260))
        val reuse = PromptCheckpoints.reuse(248, 320, 0, 299, checkpoints)
        assertEquals(Reuse(200, 0, listOf(true, false)), reuse)
    }

    @Test
    fun `with no checkpoint that serves, the whole prompt is read and every checkpoint goes`() {
        assertEquals(Reuse(0, -1, listOf(false)), PromptCheckpoints.reuse(248, 320, 0, 299, listOf(recurrent(260))))
    }

    @Test
    fun `the newest checkpoint is the one with the most tokens, in whatever order they come`() {
        assertEquals(0, PromptCheckpoints.reuse(248, 320, 0, 299, listOf(recurrent(246), recurrent(100))).restore)
    }

    // reuse: a sliding window --------------------------------------------------------------

    @Test
    fun `a sliding window that still holds the next token's window is used as it is`() {
        // 2,000 tokens through a 1,024-cell window cache: it starts at 976. The next token, at 1,600,
        // reads back to 1,089.
        val checkpoints = listOf(window(1500), window(1800))
        val reuse = PromptCheckpoints.reuse(nPrefix = 1600, nPrompt = 1700, nSwa = 512, livePosMin = 976, checkpoints = checkpoints)
        assertEquals(Reuse(1600, -1, listOf(true, false)), reuse)
    }

    @Test
    fun `a sliding window that lost what the next token reads goes on from the newest checkpoint's end`() {
        // The next token, at 1,200, reads back to 689, which the cache (from 976) no longer holds.
        // The checkpoint after 1,100 holds 588 to 1,099: all that the token at 1,100 reads.
        val reuse = PromptCheckpoints.reuse(nPrefix = 1200, nPrompt = 1300, nSwa = 512, livePosMin = 976, checkpoints = listOf(window(1100)))
        assertEquals(Reuse(1100, 0, listOf(true)), reuse)
    }

    @Test
    fun `a window checkpoint one token past the shared prefix still serves and is dropped once restored`() {
        // Its last cell, at 1,099, holds a token the prompt does not share; reading from 1,099 again
        // replaces it, and the token there reads back to 588, where the checkpoint starts.
        val reuse = PromptCheckpoints.reuse(nPrefix = 1099, nPrompt = 1300, nSwa = 512, livePosMin = 976, checkpoints = listOf(window(1100)))
        assertEquals(Reuse(1099, 0, listOf(false)), reuse)
    }

    @Test
    fun `a window checkpoint one past a prompt of exactly its length does not serve the last token read again`() {
        // A prompt of 1,000 tokens kept whole reads its token at 999 again, which reads back to 488;
        // the checkpoint after 1,001 holds 489 to 1,000. The one after 996 serves instead.
        val checkpoints = listOf(window(996), window(1001))
        val reuse = PromptCheckpoints.reuse(nPrefix = 1000, nPrompt = 1000, nSwa = 512, livePosMin = 900, checkpoints = checkpoints)
        assertEquals(Reuse(996, 0, listOf(true, false)), reuse)
    }

    @Test
    fun `a window checkpoint a cell short of its window serves a read from its end only`() {
        // Saved at the start of a read whose cache started at the window's edge: it holds 489 to
        // 999, which the token at 1,000 reads, but not 488, which the token at 999 would.
        val short = window(1000, posMin = 489)
        assertEquals(Reuse(1000, 0, listOf(true)), PromptCheckpoints.reuse(1200, 1300, 512, 976, listOf(short)))
        assertEquals(
            "a prompt of exactly 1,000 tokens reads 999 again",
            Reuse(0, -1, listOf(false)),
            PromptCheckpoints.reuse(1000, 1000, 512, 976, listOf(short)),
        )
    }

    @Test
    fun `a short prompt on a sliding window uses the cache while it starts at position 0`() {
        // The next token reads back to 0, which a cache starting at 0 holds; llama.cpp's server
        // would read the whole prompt again here.
        assertEquals(Reuse(100, -1, emptyList()), PromptCheckpoints.reuse(100, 140, nSwa = 512, livePosMin = 0, checkpoints = emptyList()))
    }

    @Test
    fun `a window checkpoint that starts after what the next token reads is not used`() {
        // The token at 1,150 reads back to 639: a checkpoint from 700 lacks it.
        assertEquals(Reuse(0, -1, listOf(false)), PromptCheckpoints.reuse(1200, 1300, 512, 976, listOf(window(1150, posMin = 700))))
    }

    @Test
    fun `a prompt with older turns trimmed goes on from the end of the system prompt`() {
        // A 6,024-token chat trimmed to its system prompt (1,500 tokens) and its newest turns: it
        // shares the first user message's opening delimiter, and Spark's window cache, wrapped far
        // past it, serves none of it.
        val checkpoints = listOf(window(1500), window(5800), window(6020))
        val reuse = PromptCheckpoints.reuse(nPrefix = 1503, nPrompt = 4000, nSwa = 512, livePosMin = 5500, checkpoints = checkpoints)
        assertEquals(Reuse(1500, 0, listOf(true, false, false)), reuse)
    }

    // positions ----------------------------------------------------------------------------

    private fun positions(
        nPrompt: Int,
        start: Int = 0,
        nBatch: Int = 512,
        nUbatch: Int = 512,
        firstUserStart: Int = -1,
        lastUserStart: Int = -1,
        kept: List<Int> = emptyList(),
    ) = PromptCheckpoints.positions(nPrompt, start, nBatch, nUbatch, firstUserStart, lastUserStart, kept)

    @Test
    fun `a prompt is checkpointed a batch before its end and four tokens before it`() {
        assertEquals(listOf(2488, 2996), positions(3000))
    }

    @Test
    fun `the start of the last user message is checkpointed too`() {
        assertEquals(listOf(2488, 2900, 2996), positions(3000, lastUserStart = 2900))
    }

    @Test
    fun `the start of the first user message, the end of the system prompt, is checkpointed too`() {
        assertEquals(listOf(1500, 5512, 5800, 6020), positions(6024, firstUserStart = 1500, lastUserStart = 5800))
    }

    @Test
    fun `points the cache already holds are left out`() {
        assertEquals(listOf(2900, 2996), positions(3000, start = 2600, firstUserStart = 1500, lastUserStart = 2900))
        assertEquals("the point the prompt starts reading at counts", listOf(2996), positions(3000, start = 2996))
    }

    @Test
    fun `a short last user message keeps the checkpoint four tokens before the end`() {
        // Its start serves an edit of it, the other a regenerated reply; both stay, however close.
        assertEquals(listOf(2488, 2980, 2996), positions(3000, lastUserStart = 2980))
    }

    @Test
    fun `a small batch keeps both end points`() {
        // n - min(n_batch, 4 + n_ubatch): with a batch of 8 that is 8 before the end.
        assertEquals(listOf(192, 196), positions(200, nBatch = 8, nUbatch = 8))
    }

    @Test
    fun `a point a kept checkpoint already holds is not made again`() {
        // A regenerated reply restored from the checkpoint at 2,996 and reads from there.
        assertEquals(emptyList<Int>(), positions(3000, start = 2996, kept = listOf(2996)))
    }

    @Test
    fun `the first user message's start close to a kept checkpoint is left out`() {
        assertEquals(listOf(2488, 2996), positions(3000, start = 1490, firstUserStart = 1500, kept = listOf(1490)))
    }

    @Test
    fun `the first tokens of a prompt are never checkpointed`() {
        assertEquals(emptyList<Int>(), positions(30, firstUserStart = 1, lastUserStart = 1))
        assertEquals(listOf(36), positions(40))
    }

    // evictions ----------------------------------------------------------------------------

    @Test
    fun `a new checkpoint that fits next to the others evicts nothing`() {
        val kept = listOf(recurrent(100, 50 * mib), recurrent(200, 50 * mib))
        assertEquals(emptyList<Int>(), PromptCheckpoints.evictions(kept, 300, 50 * mib))
    }

    @Test
    fun `at the count cap the earliest is spared and the next fewest tokens go`() {
        // The earliest is the end of the system prompt, which a trimmed history reads again from.
        val kept = listOf(recurrent(300), recurrent(100), recurrent(200))
        assertEquals(listOf(2), PromptCheckpoints.evictions(kept, 400, mib))
    }

    @Test
    fun `a new checkpoint earlier than every kept one takes the spared place`() {
        val kept = listOf(window(2000), window(3000), window(4000))
        assertEquals(listOf(0), PromptCheckpoints.evictions(kept, 1500, mib))
    }

    @Test
    fun `the memory cap evicts the others first and the earliest only when nothing else makes room`() {
        val kept = listOf(recurrent(100, 90 * mib), recurrent(200, 90 * mib))
        assertEquals(listOf(1), PromptCheckpoints.evictions(kept, 300, 54 * mib))
        assertEquals(listOf(0, 1), PromptCheckpoints.evictions(kept, 300, 150 * mib))
    }

    @Test
    fun `a checkpoint over the cap alone, or with no size, is not made`() {
        assertNull(PromptCheckpoints.evictions(emptyList(), 100, PromptCheckpoints.MAX_BYTES + 1))
        assertNull(PromptCheckpoints.evictions(emptyList(), 100, 0))
    }

    @Test
    fun `one at the same point is replaced`() {
        assertEquals(listOf(1), PromptCheckpoints.evictions(listOf(recurrent(100), recurrent(200)), 200, mib))
    }

    @Test
    fun `Spark-X2_6 keeps its system prompt's checkpoint and two more`() {
        assertTrue(3 * sparkCheckpointBytes <= PromptCheckpoints.MAX_BYTES)
        val two = listOf(window(1500, bytes = sparkCheckpointBytes), window(5512, bytes = sparkCheckpointBytes))
        assertEquals(emptyList<Int>(), PromptCheckpoints.evictions(two, 5800, sparkCheckpointBytes))
        val three = two + window(5800, bytes = sparkCheckpointBytes)
        assertEquals("the system prompt's stays", listOf(1), PromptCheckpoints.evictions(three, 6020, sparkCheckpointBytes))
    }

    // the window cache ---------------------------------------------------------------------

    @Test
    fun `a window whose state fits the cap is cut to its window`() {
        // Spark-X2.6: 512 cells of 36 layers counted (27 have the window), 4 KV heads of 256.
        assertEquals(512L * 36 * 4 * 512 * 2, PromptCheckpoints.windowStateBytes(512, 36, 2560, 16, 4, 256, 256))
        assertFalse(PromptCheckpoints.keepsWindowWhole(512, 36, 2560, 16, 4, 256, 256))
        // LFM3: its first layer is a convolution with no KV heads, so the 16 query heads count.
        assertEquals(256L * 24 * 16 * 256 * 2, PromptCheckpoints.windowStateBytes(256, 24, 2048, 16, 0, 128, 128))
        assertFalse(PromptCheckpoints.keepsWindowWhole(256, 24, 2048, 16, 0, 128, 128))
    }

    @Test
    fun `a window whose state could not fit the cap keeps its cache full-size`() {
        // A 4,096-token window on 32 layers of 8 KV heads of 128: 512 MiB a window.
        assertEquals(512 * mib, PromptCheckpoints.windowStateBytes(4096, 32, 4096, 32, 8, 128, 128))
        assertTrue(PromptCheckpoints.keepsWindowWhole(4096, 32, 4096, 32, 8, 128, 128))
        assertTrue("native code reads the same answer", PromptCheckpoints.keepsWindowWholeForNative(4096, 32, 4096, 32, 8, 128, 128))
    }

    @Test
    fun `a head size the file leaves out is the embedding over the heads, and no window keeps nothing`() {
        assertEquals(512L * 36 * 4 * (160 + 160) * 2, PromptCheckpoints.windowStateBytes(512, 36, 2560, 16, 4, 0, 0))
        assertEquals(0L, PromptCheckpoints.windowStateBytes(0, 36, 2560, 16, 4, 256, 256))
        assertFalse(PromptCheckpoints.keepsWindowWhole(0, 36, 2560, 16, 4, 256, 256))
    }

    // native layout ------------------------------------------------------------------------

    @Test
    fun `native code reads the reuse as tokens kept, the checkpoint to restore, then each one's fate`() {
        val triples = intArrayOf(200, 199, 199, 260, 259, 259)
        assertArrayEquals(intArrayOf(200, 0, 1, 0), PromptCheckpoints.reuseForNative(248, 320, 0, 299, triples))
    }

    @Test
    fun `native code gets the positions and the evictions as the typed functions answer`() {
        assertArrayEquals(intArrayOf(1500, 2488, 2900, 2996), PromptCheckpoints.positionsForNative(3000, 0, 512, 512, 1500, 2900, IntArray(0)))
        val triples = intArrayOf(300, 299, 299, 100, 99, 99, 200, 199, 199)
        assertArrayEquals(intArrayOf(2), PromptCheckpoints.evictionsForNative(triples, longArrayOf(mib, mib, mib), 400, mib))
        assertNull(PromptCheckpoints.evictionsForNative(IntArray(0), LongArray(0), 100, PromptCheckpoints.MAX_BYTES + 1))
    }

    @Test
    fun `checkpoints that do not come as whole triples are refused`() {
        assertThrows(IllegalArgumentException::class.java) { PromptCheckpoints.reuseForNative(10, 20, 0, 9, intArrayOf(5, 4)) }
        assertThrows(IllegalArgumentException::class.java) {
            PromptCheckpoints.evictionsForNative(intArrayOf(5, 4, 4), LongArray(0), 10, mib)
        }
    }
}
