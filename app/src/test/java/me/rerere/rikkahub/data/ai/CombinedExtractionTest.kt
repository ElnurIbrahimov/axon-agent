package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.data.ai.memory.MemoryOp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M01 - the combined memories+commitments prompt and its reply parser. */
class CombinedExtractionTest {

    @Test
    fun `combined prompt carries both contracts, the offered ids and the exchange`() {
        val prompt = buildCombinedExtractionPrompt(
            exchange = "User: I will send Sarah the draft on Friday\nAssistant: Noted.",
            existing = listOf(12 to "User uses VS Code"),
        )
        assertTrue(prompt.contains("{\"memories\":{\"ops\":[...]},\"commitments\":[...]}"))
        assertTrue(prompt.contains("Memories rules:"))
        assertTrue(prompt.contains("Commitments rules:"))
        assertTrue(prompt.contains("id=12"))
        assertTrue(prompt.contains("\"reason\":\"conflict\""))
        assertTrue(prompt.contains("User: I will send Sarah the draft on Friday"))
    }

    @Test
    fun `combined prompt marks a long memory read-only, like the memory-only prompt`() {
        val long = me.rerere.rikkahub.data.ai.memory.extractionOffer(3, "User's notes: " + "x".repeat(900))
        val prompt = buildCombinedExtractionPrompt(exchange = "User: hi\nAssistant: hello", existing = listOf(long))
        assertTrue(prompt.contains("never update them"))
    }

    @Test
    fun `combined replies split into ops and drafts`() {
        val raw = "{\"memories\":{\"ops\":[{\"op\":\"add\",\"content\":\"User prefers Vim over VS Code for edits\"}]}," +
            "\"commitments\":[{\"text\":\"Send Sarah the draft\",\"due\":null}]}"
        val (ops, drafts) = parseCombinedExtraction(raw)
        assertEquals(1, ops.size)
        assertEquals(MemoryOp.Add("User prefers Vim over VS Code for edits"), ops[0])
        assertEquals(1, drafts.size)
        assertEquals("Send Sarah the draft", drafts[0].text)
    }

    @Test
    fun `a malformed half degrades without losing the other`() {
        val raw = "{\"memories\":\"garbage-not-an-object\",\"commitments\":[{\"text\":\"Call the bank tomorrow morning\",\"due\":null}]}"
        val (ops, drafts) = parseCombinedExtraction(raw)
        assertEquals(0, ops.size)
        assertEquals(1, drafts.size)
    }

    @Test
    fun `empty and garbage replies parse to empty pairs`() {
        for (raw in listOf("", "no json", "{broken", "{}")) {
            val (ops, drafts) = parseCombinedExtraction(raw)
            assertTrue("ops for '$raw'", ops.isEmpty())
            assertTrue("drafts for '$raw'", drafts.isEmpty())
        }
    }

    @Test
    fun `fenced combined json parses`() {
        val raw = "```json\n{\"memories\":{\"ops\":[]},\"commitments\":[{\"text\":\"Water the plants every Sunday\",\"due\":null}]}\n```"
        val (_, drafts) = parseCombinedExtraction(raw)
        assertEquals(1, drafts.size)
    }
}
