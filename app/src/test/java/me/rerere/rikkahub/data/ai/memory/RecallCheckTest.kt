package me.rerere.rikkahub.data.ai.memory

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecallCheckTest {

    @Test
    fun `the check asks about live memories spread over the store`() {
        val rows = (1..50).map { AssistantMemory(id = it, content = "m$it", tags = if (it == 1) "archived" else null) }
        val picked = pickRecallMemories(rows, max = 5)
        assertEquals(5, picked.size)
        assertTrue(picked.none { it.id == 1 })
        assertEquals(picked.map { it.id }.sorted(), picked.map { it.id })
        assertEquals(3, pickRecallMemories(rows.drop(1).take(3)).size)
    }

    @Test
    fun `questions parse only for the memories that were asked about`() {
        val answer = """{"questions":[{"id":3,"q":"Where does my sister live?"},{"id":99,"q":"unknown id"},{"id":4,"q":"?"}]}"""
        assertEquals(mapOf(3 to "Where does my sister live?"), parseRecallQuestions(answer, setOf(3, 4)))
    }

    @Test
    fun `a run scores top-5 hits, keeps its questions, and rewrites one when its memory changes`() = runBlocking<Unit> {
        val dir = Files.createTempDirectory("recall").toFile()
        var asked = 0
        val memories = mutableListOf(
            AssistantMemory(id = 1, content = "User's sister Nigar lives in Baku"),
            AssistantMemory(id = 2, content = "User prefers green tea"),
        )
        val check = RecallCheck(
            dir = dir,
            ask = { prompt ->
                asked++
                val ids = Regex("""id=(\d+)""").findAll(prompt).map { it.groupValues[1] }.toList()
                """{"questions":[${ids.joinToString(",") { """{"id":$it,"q":"question about $it"}""" }}]}"""
            },
            // Only memory 1 is findable.
            search = { _, query, _ -> if (query.endsWith("1")) listOf(memories[0]) else emptyList() },
        )
        val first = check.run("global", memories, nowMs = 1)!!
        assertEquals(1, first.found)
        assertEquals(2, first.total)
        assertEquals(1, asked)

        check.run("global", memories, nowMs = 2)
        assertEquals(1, asked)

        memories[1] = memories[1].copy(content = "User prefers black tea now")
        check.run("global", memories, nowMs = 3)
        assertEquals(2, asked)
        assertEquals(3, check.state().runs.size)
        dir.deleteRecursively()
    }

    @Test
    fun `only the first five ranked rows count, pinned rows left out`() {
        val pinned = (100..103).map { AssistantMemory(id = it, content = "p$it", pinned = true) }
        val ranked = (1..8).map { AssistantMemory(id = it, content = "m$it") }
        val served = pinned + ranked
        assertTrue(recalledInTopK(served, memoryId = 5))
        // Row 7 is served (an entity or hop extra) but is not in the first five ranked rows.
        assertFalse(recalledInTopK(served, memoryId = 7))
        // A pinned row is in every served set; it never counts as a hit.
        assertFalse(recalledInTopK(served, memoryId = 100))
    }

    @Test
    fun `pinned memories are never asked about`() {
        val rows = (1..6).map { AssistantMemory(id = it, content = "m$it", pinned = it <= 2) }
        assertEquals(listOf(3, 4, 5, 6), pickRecallMemories(rows).map { it.id })
    }

    @Test
    fun `a strict run compares only with the previous strict run`() {
        val runs = listOf(
            RecallRun(1, found = 18, total = 20),
            RecallRun(2, found = 12, total = 20, strict = true),
            RecallRun(3, found = 19, total = 20),
            RecallRun(4, found = 14, total = 20, strict = true),
        )
        assertEquals(2L, previousComparableRun(runs)?.atMs)
        assertEquals(null, previousComparableRun(runs.take(2)))
    }
}
