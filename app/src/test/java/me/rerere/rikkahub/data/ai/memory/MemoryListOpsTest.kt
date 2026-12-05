package me.rerere.rikkahub.data.ai.memory

import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryListOpsTest {

    private fun memory(id: Int, content: String, updatedAt: Long? = null, createdAt: Long? = null) =
        AssistantMemory(id = id, content = content, createdAt = createdAt, updatedAt = updatedAt)

    // ---- sortMemories ----

    @Test
    fun `sorts by updated desc, falling back to created, legacy rows last by id desc`() {
        val list = listOf(
            memory(1, "legacy a"),
            memory(2, "old", updatedAt = 100L),
            memory(3, "newest", updatedAt = 300L),
            memory(4, "created only", createdAt = 200L),
            memory(5, "legacy b"),
        )
        assertEquals(listOf(3, 4, 2, 5, 1), sortMemories(list).map { it.id })
    }

    @Test
    fun `updated wins over created for the same row`() {
        val list = listOf(
            memory(1, "a", updatedAt = 10L, createdAt = 500L),
            memory(2, "b", updatedAt = 20L),
        )
        assertEquals(listOf(2, 1), sortMemories(list).map { it.id })
    }

    // ---- filterMemories ----

    @Test
    fun `blank query passes everything through`() {
        val list = listOf(memory(1, "a"), memory(2, "b"))
        assertEquals(list, filterMemories(list, "   "))
        assertEquals(list, filterMemories(list, ""))
    }

    @Test
    fun `filters case-insensitively on content substring`() {
        val list = listOf(
            memory(1, "User prefers DARK mode"),
            memory(2, "User is learning Kotlin"),
        )
        assertEquals(listOf(1), filterMemories(list, "dark").map { it.id })
        assertEquals(listOf(2), filterMemories(list, "KOTLIN").map { it.id })
        assertEquals(emptyList<Int>(), filterMemories(list, "missing").map { it.id })
    }

    @Test
    fun `token ranking matches out-of-order words like the tool fallback`() {
        // deep-10 07-F7 - substring-only matching missed "car is blue" for "blue car".
        val list = listOf(
            memory(1, "User's car is blue"),
            memory(2, "User drives a blue van"),
            memory(3, "User prefers trains"),
        )
        assertEquals(listOf(1, 2), filterMemories(list, "blue car").map { it.id })
    }

    // ---- approximateTokens ----

    @Test
    fun `estimates tokens at four chars per token`() {
        assertEquals(0, approximateTokens(emptyList()))
        assertEquals(2, approximateTokens(listOf(memory(1, "abcdefgh"))))
        assertEquals(3, approximateTokens(listOf(memory(1, "abcd"), memory(2, "abcdefgh"))))
    }

    // ---- reviewCandidatesOf (Memory SOTA program) ----

    private fun reviewRow(
        id: Int,
        updatedAt: Long?,
        usedCount: Int = 0,
        pinned: Boolean = false,
        reviewedAt: Long? = null,
    ) = AssistantMemory(
        id = id,
        content = "fact $id",
        createdAt = updatedAt,
        updatedAt = updatedAt,
        usedCount = usedCount,
        pinned = pinned,
        reviewedAt = reviewedAt,
    )

    @Test
    fun `change digest separates new from updated within the window`() {
        val now = 1_000_000_000_000L
        val rows = listOf(
            reviewRow(1, updatedAt = now - 1_000L),                       // created this week
            reviewRow(2, updatedAt = now - 1_000L).let {
                it.copy(createdAt = now - REVIEW_STALE_MS, updatedAt = now - 1_000L)
            },                                                            // old but touched
            reviewRow(3, updatedAt = now - REVIEW_STALE_MS),              // untouched
        )
        assertEquals(1 to 1, memoryChangeDigest(rows, now))
        assertEquals(0 to 0, memoryChangeDigest(emptyList(), now))
    }

    @Test
    fun `review queue flags old never-served unpinned rows only`() {
        val now = 1_000_000_000_000L
        val stale = REVIEW_STALE_MS + 1
        val rows = listOf(
            reviewRow(1, updatedAt = now - stale),
            reviewRow(2, updatedAt = now - 5_000L),
            reviewRow(3, updatedAt = now - stale, usedCount = 3),
            reviewRow(4, updatedAt = now - stale, pinned = true),
            reviewRow(5, updatedAt = now - stale, reviewedAt = now - 1_000L),
            reviewRow(6, updatedAt = now - stale, reviewedAt = now - REVIEW_SNOOZE_MS - 1),
            reviewRow(7, updatedAt = null),
        )

        assertEquals(listOf(1, 6), reviewCandidatesOf(rows, now).map { it.id })
    }

    // ---- improve-10 M20 - age signals + time-bound review nudges ----

    @Test
    fun `age signal dates old memories only`() {
        val now = 1_000_000_000_000L
        val old = reviewRow(1, updatedAt = now - MEMORY_AGE_SIGNAL_MS - 1)
        assertTrue(memoryAgeSignalDate(old, now)!!.matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
        assertNull(memoryAgeSignalDate(reviewRow(2, updatedAt = now - 1_000L), now))
        assertNull(memoryAgeSignalDate(reviewRow(3, updatedAt = null), now))
    }

    @Test
    fun `time-bound facts join the review queue early even when served`() {
        val now = 1_000_000_000_000L
        val rows = listOf(
            reviewRow(1, updatedAt = now - REVIEW_STALE_MS)
                .let { it.copy(content = "Appointment with Dr. Ali on March 5") },
            reviewRow(2, updatedAt = now - TIME_BOUND_STALE_MS - 1)
                .let { it.copy(content = "Passport expires 2027", usedCount = 2) },
            reviewRow(3, updatedAt = now - 1_000L)
                .let { it.copy(content = "Deadline tomorrow") },
        )
        assertEquals(listOf(1, 2), reviewCandidatesOf(rows, now).map { it.id })
    }

    @Test
    fun `time-bound sniffing covers years months and scheduling words`() {
        assertTrue(looksTimeBound("renewal due 2027"))
        assertTrue(looksTimeBound("dinner with Sarah in December"))
        assertTrue(looksTimeBound("tax deadline is coming"))
        assertTrue(!looksTimeBound("prefers dark mode"))
        assertTrue(!looksTimeBound("may be worth trying")) // May excluded: verb collision
    }
}
