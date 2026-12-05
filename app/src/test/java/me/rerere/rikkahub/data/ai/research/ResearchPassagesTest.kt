package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResearchPassagesTest {

    private fun filler(paragraphs: Int, topic: String = "gardening") =
        (1..paragraphs).joinToString("\n\n") { "Paragraph $it talks about $topic and seasonal routines in some detail." }

    private fun source(id: String, text: String?, readError: String? = null, sub: String? = null) =
        ResearchSource(id = id, title = id, url = "https://$id.example/", domain = "$id.example", text = text, readError = readError, forSubQuestion = sub)

    @Test
    fun `short paragraphs are packed into passages under the target size`() {
        val passages = chunkPassages("s1", filler(60), target = 400)
        assertTrue(passages.size > 1)
        assertTrue(passages.all { it.text.length <= 400 })
        assertEquals((0 until passages.size).toList(), passages.map { it.index })
        assertEquals("s1.0", passages.first().id)
    }

    @Test
    fun `a page without paragraph breaks is split on sentence ends`() {
        val rendered = (1..80).joinToString(" ") { "Sentence number $it ends here." }
        val passages = chunkPassages("s1", rendered, target = 300)
        assertTrue(passages.size > 1)
        assertTrue(passages.all { it.text.length <= 300 })
        assertTrue(passages.all { it.text.trimEnd().endsWith(".") })
    }

    @Test
    fun `the reader's truncation note is not page content`() {
        val passages = chunkPassages("s1", "Real text.\n\n[source truncated]")
        assertFalse(passages.any { it.text.contains("[source truncated]") })
    }

    @Test
    fun `a fact deep in a long page is selected`() {
        val page = filler(120) + "\n\nThe home battery price fell to 152 dollars per kWh in 2024.\n\n" + filler(40)
        val picked = selectSourcePassages("home battery price per kWh", listOf(source("a", page)), budgetChars = 3_000)
        assertTrue(picked.getValue("a").contains("152 dollars per kWh"))
    }

    @Test
    fun `every read source keeps at least one passage and the budget holds`() {
        val sources = listOf(
            source("a", filler(50, "battery prices")),
            source("b", filler(50, "battery chemistry")),
            source("c", filler(50, "gardening")),
            source("d", null, readError = "http_403"),
        )
        val picked = selectSourcePassages("battery prices", sources, budgetChars = 4_000)
        assertEquals(setOf("a", "b", "c"), picked.keys)
        assertTrue(picked.values.sumOf { it.length } <= 4_000 + 3 * 20)
    }

    @Test
    fun `sub-questions pull their own passages`() {
        val page = filler(30, "weather") + "\n\nLithium iron phosphate cells last about 6000 cycles.\n\n" +
            filler(30, "weather") + "\n\nInstallation costs average 1000 dollars.\n\n" + filler(30, "weather")
        val picked = selectSourcePassages(
            "home battery",
            listOf(source("a", page, sub = "how many cycles do lithium iron phosphate cells last")),
            budgetChars = 2_400,
        )
        assertTrue(picked.getValue("a").contains("6000 cycles"))
    }

    @Test
    fun `non-adjacent passages are joined with an elision mark`() {
        val page = "Alpha battery fact.\n\n" + filler(120) + "\n\nOmega battery fact."
        val picked = selectSourcePassages("battery fact", listOf(source("a", page)), budgetChars = 4_000)
        val text = picked.getValue("a")
        assertTrue(text.contains("Alpha battery fact"))
        assertTrue(text.contains("Omega battery fact"))
        assertTrue(text.contains("[…]"))
    }

    @Test
    fun `a passage that starts inside a table repeats the table's header row`() {
        val header = "| Rank | Hotel | Rooms |\n| --- | --- | --- |"
        val rows = (1..80).joinToString("\n\n") { "| $it | Grand Hotel Number $it | ${3_000 + it} |" }
        val passages = chunkPassages("s1", "Intro paragraph.\n\n$header\n\n$rows\n\nAfter the table.", target = 400)

        val later = passages.drop(1).filter { it.text.contains("Grand Hotel") }
        assertTrue(passages.size.toString(), later.size > 2)
        assertTrue(later.joinToString("\n---\n") { it.text }, later.all { it.text.startsWith(header) })
    }

    @Test
    fun `a long page keeps its opening and the part that matches what it was found for`() {
        val page = filler(400) + "\n\nThe home battery price fell to 152 dollars per kWh in 2024.\n\n" + filler(100)
        assertTrue(page.length > 24_000)

        val kept = focusedSlice(page, "home battery price per kWh", 24_000)

        assertTrue(kept.length <= 24_000)
        assertTrue(kept.startsWith("Paragraph 1 talks"))
        assertTrue("the answer in the back half survives the cut", kept.contains("152 dollars per kWh"))
        assertTrue(kept.contains("[…]"))
        // With nothing to focus on, the head is kept as before.
        assertEquals(page.take(24_000), focusedSlice(page, null, 24_000))
        assertEquals("short", focusedSlice("short", "anything", 24_000))
    }
}
