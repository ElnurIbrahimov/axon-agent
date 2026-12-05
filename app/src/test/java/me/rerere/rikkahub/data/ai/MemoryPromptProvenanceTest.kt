package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.BeliefView
import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Memory plan 1.7 - the recall JSON says how a row is known, but only when that changes how the
 * model should treat it. A plain row he said (or set himself) and that Axon is sure of keeps
 * exactly today's bytes; hedged, inferred, seen and low-confidence rows get "how" and
 * "confidence"; rows he asked Axon not to bring up never reach the prompt.
 */
class MemoryPromptProvenanceTest {

    private val now = System.currentTimeMillis()
    private val day = 86_400_000L

    private fun belief(
        id: Int,
        source: BeliefSource,
        confidence: Double,
        hedge: String? = null,
        quiet: Boolean = false,
    ) = BeliefView(
        memoryId = id,
        source = source,
        hedge = hedge,
        conf0 = confidence,
        confidence = confidence,
        support = 0,
        against = 0,
        lastTestedAt = null,
        nextTestAt = null,
        labileUntil = null,
        hyperStage = 0,
        quiet = quiet,
        backfilled = true,
    )

    private fun memory(id: Int, content: String, tags: String? = null, pinned: Boolean = false) =
        AssistantMemory(id = id, content = content, createdAt = now - day, tags = tags, pinned = pinned)

    /** Every row object the section carries, by id (the arrays are pretty-printed, one per block). */
    private fun rows(prompt: String): Map<Int, JsonObject> {
        val found = mutableMapOf<Int, JsonObject>()
        val lines = prompt.lines()
        var start = -1
        lines.forEachIndexed { index, line ->
            if (line == "[") start = index
            if (line == "]" && start >= 0) {
                val array = Json.parseToJsonElement(lines.subList(start, index + 1).joinToString("\n")) as JsonArray
                array.forEach { element ->
                    val row = element as JsonObject
                    found[(row["id"] as JsonPrimitive).intOrNull!!] = row
                }
                start = -1
            }
        }
        return found
    }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.content

    @Test
    fun `plain sure rows he said or set himself keep today's exact bytes`() {
        val memories = listOf(
            memory(1, "User lives in Baku"),
            memory(2, "User wants short replies", tags = "kind:preference"),
            memory(3, "User is allergic to peanuts", pinned = true),
            memory(4, "User's sister is called Leyla"),
        )
        val beliefs = mapOf(
            1 to belief(1, BeliefSource.SAID, 0.85),
            2 to belief(2, BeliefSource.SAID, 0.92),
            3 to belief(3, BeliefSource.OWNER, 0.95),
            // Fairly sure with no hedge is still a plain row: no line to add.
            4 to belief(4, BeliefSource.SAID, 0.70),
        )
        assertEquals(buildMemoryPrompt(memories), buildMemoryPrompt(memories, beliefs = beliefs))
    }

    @Test
    fun `a hedged row keeps his words and is marked low`() {
        val prompt = buildMemoryPrompt(
            listOf(memory(5, "User's dentist appointment is on 15 Dec")),
            beliefs = mapOf(5 to belief(5, BeliefSource.SAID, 0.40, hedge = "maybe 15 Dec")),
        )
        val row = rows(prompt).getValue(5)
        assertEquals("he said, unsure: 'maybe 15 Dec'", row.text("how"))
        assertEquals("low", row.text("confidence"))
    }

    @Test
    fun `a fairly sure hedged row names the hedge without the low mark`() {
        val prompt = buildMemoryPrompt(
            listOf(memory(6, "User will visit Ganja in spring")),
            beliefs = mapOf(6 to belief(6, BeliefSource.SAID, 0.60, hedge = "I think")),
        )
        val row = rows(prompt).getValue(6)
        assertEquals("he said, fairly sure: 'I think'", row.text("how"))
        assertNull(row["confidence"])
    }

    @Test
    fun `inferred and seen rows say so`() {
        val prompt = buildMemoryPrompt(
            listOf(
                memory(7, "User seems to work late on Fridays"),
                memory(8, "User's flight to Berlin leaves at 09:40"),
            ),
            beliefs = mapOf(
                7 to belief(7, BeliefSource.INFERRED, 0.50),
                8 to belief(8, BeliefSource.SEEN, 0.80),
            ),
        )
        val shown = rows(prompt)
        assertEquals("inferred by Axon, unconfirmed", shown.getValue(7).text("how"))
        assertEquals("low", shown.getValue(7).text("confidence"))
        assertEquals("seen in a tool result", shown.getValue(8).text("how"))
        assertNull(shown.getValue(8)["confidence"])
    }

    @Test
    fun `a said row that fell below the line is marked low`() {
        val prompt = buildMemoryPrompt(
            listOf(memory(9, "User drives a Toyota")),
            beliefs = mapOf(9 to belief(9, BeliefSource.SAID, 0.30)),
        )
        val row = rows(prompt).getValue(9)
        assertEquals("he said, unsure", row.text("how"))
        assertEquals("low", row.text("confidence"))
    }

    @Test
    fun `accepted advice keeps its source line and gets no second label`() {
        val memories = listOf(memory(10, "User will try a standing desk", tags = "source:assistant"))
        val beliefs = mapOf(10 to belief(10, BeliefSource.ADVICE, 0.70))
        val withBeliefs = buildMemoryPrompt(memories, beliefs = beliefs)
        assertEquals(buildMemoryPrompt(memories), withBeliefs)
        val row = rows(withBeliefs).getValue(10)
        assertEquals("suggested by the assistant, accepted by the owner", row.text("source"))
        assertNull(row["how"])
    }

    @Test
    fun `advice without the old tag is labelled by how`() {
        val prompt = buildMemoryPrompt(
            listOf(memory(11, "User will read before bed")),
            beliefs = mapOf(11 to belief(11, BeliefSource.ADVICE, 0.70)),
        )
        assertEquals("suggested by the assistant, accepted", rows(prompt).getValue(11).text("how"))
    }

    @Test
    fun `a quiet row never reaches the prompt`() {
        val memories = listOf(
            memory(12, "User's divorce was hard"),
            memory(13, "User lives in Baku"),
        )
        val beliefs = mapOf(
            12 to belief(12, BeliefSource.SAID, 0.90, quiet = true),
            13 to belief(13, BeliefSource.SAID, 0.90),
        )
        val prompt = buildMemoryPrompt(memories, beliefs = beliefs)
        val shown = rows(prompt)
        assertFalse("quiet row omitted", 12 in shown)
        assertFalse(prompt.contains("divorce"))
        assertNotNull(shown[13])
        // Not counted as "omitted by the caps" either: he asked for it to stay out.
        assertFalse(prompt.contains("Showing"))
        assertTrue("selection never picks a quiet row", selectMemories(memories, beliefs = beliefs).none { it.id == 12 })
    }

    @Test
    fun `only quiet rows means no section at all`() {
        val prompt = buildMemoryPrompt(
            listOf(memory(14, "User's old address")),
            beliefs = mapOf(14 to belief(14, BeliefSource.SAID, 0.90, quiet = true)),
        )
        assertEquals("", prompt)
    }

    @Test
    fun `two rows that differ only by a day are both served`() {
        val memories = listOf(
            memory(15, "User has a dentist appointment on 3 March"),
            memory(16, "User has a dentist appointment on 5 March"),
        )
        assertEquals(listOf(15, 16), selectMemories(memories).map { it.id })
    }

    @Test
    fun `the how line is charged to the row budget`() {
        val content = "x".repeat(300)
        val memories = (1..40).map { memory(100 + it, "$content $it") }
        val beliefs = memories.associate { it.id to belief(it.id, BeliefSource.INFERRED, 0.50) }
        val plain = selectMemories(memories, memoryBudgetFor(4_096))
        val labelled = selectMemories(memories, memoryBudgetFor(4_096), beliefs)
        assertTrue("labelled rows cost more (${labelled.size} vs ${plain.size})", labelled.size < plain.size)
    }
}
