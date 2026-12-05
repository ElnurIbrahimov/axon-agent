package me.rerere.rikkahub.data.ai.memory

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** M2 - the nightly pass marks what today's memories made untrue, and only that. */
class MemoryStalenessPassTest {

    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    private fun row(id: Int, content: String, ageDays: Double, tags: String? = null) =
        AssistantMemory(id = id, content = content, createdAt = now - (ageDays * day).toLong(), tags = tags)

    private val cycling = row(1, "User cycles to work every day", 40.0)
    private val berlin = row(2, "User lives in Berlin", 300.0)
    private val tea = row(3, "User likes green tea", 20.0)
    private val archived = row(4, "User drives a Golf", 30.0, tags = "archived")
    private val leg = row(10, "User broke their leg and is on crutches for six weeks", 0.2)

    @Test
    fun `only rows from the last day are checked, against older live ones`() {
        assertEquals(listOf(10), MemoryStaleness.freshRows(listOf(cycling, berlin, leg, tea), now).map { it.id })
        val older = MemoryStaleness.olderOf(leg, listOf(leg, cycling, archived, tea, row(5, "User fell", 0.1)))
        assertEquals(listOf(1, 3), older.map { it.id })
        assertTrue(MemoryStaleness.olderOf(leg, listOf(cycling.copy(tags = STALE_TAG))).isEmpty())
    }

    @Test
    fun `a reply marks only offered rows it calls stale`() {
        val reply = "#1|STALE\n3|keep\n9|STALE\n2 | unknown\nnoise"
        assertEquals(listOf(1), MemoryStaleness.staleIds(reply, setOf(1, 2, 3)))
        assertEquals(emptyList<Int>(), MemoryStaleness.staleIds(null, setOf(1)))
    }

    @Test
    fun `the pass asks once per new row and marks what the model calls stale`() = runBlocking {
        val prompts = mutableListOf<String>()
        val marked = mutableListOf<Int>()
        val count = MemoryStaleness.run(
            rows = listOf(cycling, berlin, tea, leg),
            nowMs = now,
            related = { listOf(cycling, tea, berlin) },
            ask = { prompt -> prompts += prompt; "1|STALE\n3|KEEP\n2|KEEP" },
            mark = { marked += it },
        )
        assertEquals(1, count)
        assertEquals(listOf(1), marked)
        assertEquals(1, prompts.size)
        assertTrue(prompts.single().contains("NEW: User broke their leg"))
        assertTrue(prompts.single().contains("#1: User cycles to work every day"))
    }

    @Test
    fun `the check-up shows an outdated row first, next to the newer one`() {
        val old = AssistantMemory(id = 21, content = "User lives in Berlin", createdAt = now - 300 * day, tags = "slot:owner.home_city,suspect:stale")
        val newer = AssistantMemory(id = 22, content = "User moved to Munich", createdAt = now - day, tags = "slot:owner.home_city")
        val picks = weeklyReviewPicks(listOf(newer, old, tea), emptySet(), now)
        assertEquals(ReviewReason.OUTDATED, picks.first().reason)
        assertEquals(21, picks.first().memory.id)
        assertEquals(22, picks.first().other?.id)
    }

    @Test
    fun `a knock-on is checked even when the new row shares no words with it`() {
        val gym = row(6, "User goes to the gym on Mondays", 10.0, tags = "kind:fact")
        val sister = row(7, "User's sister Nigar lives in Ganja", 5.0, tags = "kind:person")
        val exam = row(8, "User has a German exam", 3.0, tags = "kind:event,event:2026-11-27")
        val related = MemoryStaleness.relatedRows(near = listOf(tea), pool = listOf(cycling, gym, sister, exam, tea, leg))
        assertEquals(tea.id, related.first().id)
        assertTrue(related.map { it.id }.containsAll(listOf(1, 6)))
        assertTrue(related.none { it.id == 7 || it.id == 8 })
        assertEquals(setOf(1, 3, 6), MemoryStaleness.olderOf(leg, related).map { it.id }.toSet())
    }
}
