package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 9.2 - the memory prompt is bounded (entries + approximate chars), order-stable
 * (caller supplies newest-first) and empty-input-safe.
 */
class MemoryInjectionCapTest {

    private fun memory(id: Int, content: String = "m$id") = AssistantMemory(id = id, content = content)

    private fun countIds(prompt: String): Int = "\"id\"".toRegex().findAll(prompt).count()

    @Test
    fun `empty input yields no section at all`() {
        assertEquals("", buildMemoryPrompt(emptyList()))
    }

    @Test
    fun `entry cap at 50 with a showing-K-of-N suffix`() {
        val memories = (1..60).map { memory(it) }
        val prompt = buildMemoryPrompt(memories)
        assertEquals(50, countIds(prompt))
        // deep-10 05-F10 - order is the caller's choice (recency or semantic); the label
        // must not claim "most recent" for a semantic ranking.
        assertTrue(prompt.contains("Showing 50 of 60 memories."))
        // Newest-first order is the caller's contract; preserved here.
        assertTrue(prompt.indexOf("\"id\": 1") < prompt.indexOf("\"id\": 50"))
    }

    @Test
    fun `char cap trims the injected set`() {
        val memories = (1..40).map { memory(it, "x".repeat(400)) }
        val prompt = buildMemoryPrompt(memories)
        val injected = countIds(prompt)
        assertTrue("fewer than all injected ($injected)", injected in 1 until 40)
        assertTrue(prompt.contains("Showing $injected of 40 memories"))
    }

    @Test
    fun `under the caps emits no suffix`() {
        val prompt = buildMemoryPrompt((1..3).map { memory(it) })
        assertTrue(!prompt.contains("Showing"))
        assertEquals(3, countIds(prompt))
    }

    @Test
    fun `selectMemories matches exactly the ids the prompt emits`() {
        // deep-10 05-F2 - the stamp set must equal the emitted set, so the selection is the
        // single source of truth for both. Invariant-based: holds however the caps evolve.
        val memories = (1..60).map { memory(it) }
        val prompt = buildMemoryPrompt(memories)
        val selectedIds = selectMemories(memories).map { it.id }
        val emittedIds = Regex("\"id\": (\\d+)").findAll(prompt).map { it.groupValues[1].toInt() }.toList()
        assertEquals(emittedIds, selectedIds)
        assertEquals(50, selectedIds.size)

        // A pathological first row cannot desync the two: whatever the builder emits, the
        // selection reports the same set (even when that set is empty or skips row 1).
        val oversizedFirst = listOf(memory(1, "x".repeat(9_000)), memory(2))
        val oversizedPrompt = buildMemoryPrompt(oversizedFirst)
        val oversizedEmitted = Regex("\"id\": (\\d+)").findAll(oversizedPrompt).map { it.groupValues[1] }.toList()
        assertEquals(oversizedEmitted, selectMemories(oversizedFirst).map { it.id.toString() })
    }

@Test
    fun `escaping-heavy rows are charged their escaped size`() {
        // deep-10 05-F10 - the payload is pretty-printed JSON: a quote in the content takes
        // two bytes after escaping. 400 quotes -> ~864 chars per row, so only 9 rows fit
        // the 8 000-char budget instead of the 12 an unescaped estimate would admit.
        val heavy = (1..12).map { memory(it, "\"".repeat(400)) }
        assertEquals(9, selectMemories(heavy).size)
    }

    @Test
    fun `an oversized row is skipped instead of emptying the section`() {
        // deep-10 05-F3 - one giant memory used to break the builder loop before ANY row
        // was added; smaller rows behind it must still be injected, and both the prompt
        // and the selection must agree on the skipped set.
        val oversizedFirst = listOf(memory(1, "x".repeat(9_000)), memory(2), memory(3))
        val prompt = buildMemoryPrompt(oversizedFirst)
        assertTrue(prompt.contains("\"id\": 2"))
        assertTrue(prompt.contains("\"id\": 3"))
        assertEquals(listOf(2, 3), selectMemories(oversizedFirst).map { it.id })
    }

    @Test
    fun `memory-off skips recall and the loop stamps only the capped set`() {
        // deep-10 05-F2 - source pins for the two wiring ends: the recall gate on the
        // assistant's memory flag, and the post-cap stamping inside the loop.
        val chat = java.io.File("src/main/java/me/rerere/rikkahub/service/ChatService.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "recall must short-circuit when the assistant has memory off",
            chat.contains("if (!assistant.enableMemory)"),
        )
        val loop = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "the loop must stamp from the post-cap selection",
            // deep-10 C23 - the per-step selection feeds a turn-scoped sink; the post-loop
            // flush stamps exactly those ids (once per turn, not once per step).
            loop.contains("onMemoriesSelected(usedMemoryIds)") &&
                loop.contains("memoryIdsToStamp(turnUsedMemories)") &&
                loop.contains("agentMemory.markUsed(stamp)"),
        )
        val adapter = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/AppAgentMemory.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "the prompt must receive the same selection the stamp used",
            adapter.contains("buildMemoryPrompt(") &&
                adapter.contains("selected = selected,") &&
                adapter.contains("previous = previous,") &&
                adapter.contains("usedIds = selected.map { it.id }"),
        )
        // Memory SOTA program - the recall query anchors on the last two user messages.
        assertTrue(
            "follow-up recall must keep its topic anchor",
            chat.contains("takeLast(2)"),
        )
    }

    @Test
    fun `near-duplicate candidates are held back while distinct rows exist`() {
        val first = memory(1, "User is allergic to peanuts and carries an EpiPen")
        val dupe = memory(2, "User is allergic to peanuts and always carries an EpiPen")
        val distinct = memory(3, "User lives in Baku")

        val selected = selectMemories(listOf(first, dupe, distinct))

        assertTrue("first pick always lands", selected.any { it.id == 1 })
        assertTrue("distinct row still fits", selected.any { it.id == 3 })
        assertFalse("near-duplicate stays out", selected.any { it.id == 2 })

        // A single shared generic token ("fact N" rows) must never read as duplication.
        val generic = (1..12).map { memory(it, "fact $it") }
        assertEquals(12, selectMemories(generic).size)
    }

    @Test
    fun `pinned memories lead the injection and are exempt from the char budget`() {
        val pinned = AssistantMemory(id = 99, content = "Allergic to peanuts", pinned = true)
        val big = (1..30).map { memory(it, "x".repeat(400)) }
        val prompt = buildMemoryPrompt(buildList { add(pinned); addAll(big) })
        assertTrue(prompt.contains("Allergic to peanuts"))
        assertTrue(prompt.indexOf("Allergic to peanuts") < prompt.indexOf("\"id\": 1"))
    }

    @Test
    fun `pinned rows have their own budget and cannot starve the rest`() {
        // Ten-lens 06-P2 - pinned content used to consume the shared 8 000-char budget,
        // so a pinned store at/over the cap pushed EVERY non-pinned row out. The pinned
        // set now draws from its own 4 000-char budget; the non-pinned pass always gets
        // the full shared cap.
        val pinned = (1..3).map { AssistantMemory(id = 900 + it, content = "p".repeat(1_300), pinned = true) }
        val regular = (1..10).map { memory(it, "x".repeat(300)) }
        val selected = selectMemories(pinned + regular)
        assertTrue("non-pinned rows must still fit alongside a full pinned set", selected.any { !it.pinned })
        assertTrue("pinned rows still lead", selected.take(2).all { it.pinned })
    }

    @Test
    fun `a pinned row over its budget is skipped, later rows still fit`() {
        // Ten-lens 06-P2 - the pinned exemption is bounded now: a single pathological
        // pinned row (over MEMORY_PINNED_MAX_CHARS) is skipped like any oversized row,
        // and the non-pinned pass keeps its full shared budget.
        val pinnedHuge = AssistantMemory(id = 7, content = "y".repeat(9_000), pinned = true)
        val selected = selectMemories(listOf(pinnedHuge, memory(8, "tiny note")))
        assertEquals(listOf(8), selected.map { it.id })
    }
}
