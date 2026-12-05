package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.db.entity.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Memory SOTA program - pure suspected-conflict pairing + token overlap. */
class SuspectedConflictTest {

    private fun entity(id: Int, content: String) = MemoryEntity(
        id = id,
        assistantId = "a",
        content = content,
    )

    private fun vec(x: Float, y: Float) = floatArrayOf(x, y)

    @Test
    fun `in-band pairs with shared tokens flag`() {
        val a = entity(1, "User lives in Baku near the sea")
        val b = entity(2, "User lives in Berlin near the park")
        val pairs = kotlinx.coroutines.runBlocking {
            suspectedConflictPairs(
                rows = listOf(a to vec(1f, 0f), b to vec(0.9f, 0.435f)),
                minSimilarity = 0.75,
                minTokenOverlap = 0.30,
                limit = 10,
            )
        }
        assertEquals(1, pairs.size)
        assertEquals(1, pairs[0].first.id)
        assertEquals(2, pairs[0].second.id)
    }

    @Test
    fun `below-band, above-band, and token strangers do not flag`() {
        val a = entity(1, "User lives in Baku")
        val b = entity(2, "User lives in Berlin")
        val c = entity(3, "Completely unrelated topic about quantum")
        // Below the suspect band.
        assertTrue(
            kotlinx.coroutines.runBlocking {
                suspectedConflictPairs(listOf(a to vec(1f, 0f), b to vec(0.5f, 0.866f)), 0.75, 0.3, 10).isEmpty()
            }
        )
        // 2026-10-22 ten-lens L04-8 - REVERSED. This used to assert that an at/above-threshold
        // pair is "merged silently elsewhere". It is not: consolidateDuplicates also demands a
        // shared subject, so "lives in Baku" / "lives in Berlin" (~0.98, one-token
        // substitution) is REFUSED by the merge - and skipping it here meant the strongest
        // contradictions were neither merged nor reported.
        val aboveBand = kotlinx.coroutines.runBlocking {
            suspectedConflictPairs(listOf(a to vec(1f, 0f), b to vec(0.98f, 0.199f)), 0.75, 0.3, 10)
        }
        assertEquals("the merge refuses this pair, so the scan must report it", 1, aboveBand.size)
        // In-band similarity but no shared tokens.
        assertTrue(
            kotlinx.coroutines.runBlocking {
                suspectedConflictPairs(listOf(a to vec(1f, 0f), c to vec(0.8f, 0.6f)), 0.75, 0.3, 10).isEmpty()
            }
        )
    }

    @Test
    fun `pairs cap at the limit, highest similarity first`() {
        val rows = (1..6).map { entity(it, "User prefers option $it for the plan") }
        val vectors = listOf(
            1f to 0f,
            0.95f to 0.31f,
            0.9f to 0.44f,
            0.85f to 0.53f,
            0.8f to 0.6f,
            0.76f to 0.65f,
        )
        val pairs = kotlinx.coroutines.runBlocking {
            suspectedConflictPairs(
                rows = rows.mapIndexed { i, e -> e to vec(vectors[i].first, vectors[i].second) },
                minSimilarity = 0.75,
                minTokenOverlap = 0.3,
                limit = 3,
            )
        }
        assertEquals(3, pairs.size)
        assertTrue(pairs[0].third >= pairs[1].third && pairs[1].third >= pairs[2].third)
    }

    @Test
    fun `token overlap is the shared fraction of the smaller side`() {
        assertEquals(1.0, tokenOverlap("alpha beta gamma", "gamma beta alpha"), 0.0)
        assertEquals(0.0, tokenOverlap("alpha beta", "gamma delta"), 0.0)
        assertTrue(tokenOverlap("user lives in baku", "user lives in berlin") >= 0.6)
    }
}
