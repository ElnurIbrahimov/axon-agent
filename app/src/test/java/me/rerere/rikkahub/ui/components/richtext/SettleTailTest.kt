package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A4 (G4): the block still being written never shows half-written Markdown raw. Open inline marks
 * are closed, a half-written link shows as its text, a half-written image or citation not at all,
 * and a half-written structure is held back for up to half a second; once a construct closes the
 * text is shown exactly as written.
 */
class SettleTailTest {

    private fun settled(text: String, nowMs: Long = 0, previous: HeldSince? = null) = settleTail(text, nowMs, previous).text

    /** The text outside code spans (between backticks), where `**` must come in pairs. */
    private fun outsideCode(text: String) = text.split('`').filterIndexed { i, _ -> i % 2 == 0 }.joinToString("")

    private fun pairs(text: String, mark: String) = outsideCode(text).windowed(mark.length).count { it == mark }

    // A tag still being written (B6 fix round 1)

    @Test
    fun `a tag the renderer draws is held until its end comes, up to its own longer limit`() {
        val text = "Look: <img src=\"https://img.exa"
        val held = settleTail(text, nowMs = 0)
        assertEquals("Look: ", held.text)
        assertEquals(TAG_HOLD_MS, held.releaseAtMs)
        assertEquals("Look: ", settled("Look: </summ"))
        assertEquals("A ", settled("A <span style=\"color: red; font-size: 1"))
        assertEquals("Note ", settled("Note <!-- for later"))
        // Past its limit it shows as written.
        assertEquals(text, settleTail(text, nowMs = TAG_HOLD_MS + 1, previous = held.held).text)
    }

    @Test
    fun `prose that only looks like a tag is held no longer than any structure`() {
        val text = "if x<y then"
        val held = settleTail(text, nowMs = 0)
        assertEquals("if x", held.text)
        assertEquals(SETTLE_HOLD_MS, held.releaseAtMs)
        // Not a tag at all: shown at once.
        assertSame("if a < b then", settled("if a < b then"))
        assertSame("so a<b, then", settled("so a<b, then"))
    }

    @Test
    fun `a whole tag, or one inside code, is not held`() {
        assertSame("Here <img src=\"a.png\"> it is", settled("Here <img src=\"a.png\"> it is"))
        assertSame("use `<img src=\"x` here", settled("use `<img src=\"x` here"))
        assertEquals("use `<img src` ", settled("use `<img src` "))
    }

    // Inline marks

    @Test
    fun `an open bold is closed, before the trailing space`() {
        assertEquals("Here is **bold**", settled("Here is **bold"))
        assertEquals("Here is **bold** ", settled("Here is **bold "))
    }

    @Test
    fun `an open italic, underscore and strikethrough are closed`() {
        assertEquals("an *italic*", settled("an *italic"))
        assertEquals("_it_", settled("_it"))
        assertEquals("~~gone~~", settled("~~gone"))
    }

    @Test
    fun `nested bold and italic close innermost first`() {
        assertEquals("**bold *both***", settled("**bold *both"))
    }

    @Test
    fun `an open code span is closed and the marks inside it are left alone`() {
        assertEquals("use `a**b`", settled("use `a**b"))
        val closed = "use `a**b` now"
        assertSame(closed, settled(closed))
    }

    @Test
    fun `a marker with nothing after it yet is left out`() {
        assertEquals("Hello ", settled("Hello **"))
        assertEquals("use ", settled("use `"))
        assertEquals("这是", settled("这是**"))
    }

    @Test
    fun `arithmetic and words with underscores are not emphasis`() {
        for (text in listOf("snake_case_name here", "2*3 is 6", "a * b * c", "x**2 grows")) {
            assertSame(text, settled(text))
        }
    }

    @Test
    fun `a code fence still open is left as it is`() {
        val open = "```kotlin\nval price = \$5 **x\n"
        assertSame(open, settled(open))
    }

    @Test
    fun `a closed code fence is skipped, the text after it settles`() {
        val text = "```\nval a = \$x **\n```\nafter **bold"
        assertEquals("$text**", settled(text))
    }

    // Links, images, citations

    @Test
    fun `a half-written link shows as its text`() {
        assertEquals("See the docs", settled("See [the docs](https://exa"))
        assertEquals("See the ", settled("See [the "))
    }

    @Test
    fun `a half-written image or citation is not shown at all`() {
        assertEquals("Look ", settled("Look ![a cat](https://x"))
        assertEquals("Look ", settled("Look ![a ca"))
        assertEquals("Prices rose ", settled("Prices rose [citation,exam"))
        assertEquals("Prices rose ", settled("Prices rose [citation,example.com](abc"))
    }

    @Test
    fun `an index is not taken for a link`() {
        val text = "the item x[i is next"
        assertSame(text, settled(text))
    }

    @Test
    fun `offsets move to where the source shows`() {
        val result = settleTail("See [the docs](https://exa", 0)
        assertEquals("See the docs", result.text)
        assertEquals(4, result.toShown(5)) // "t" of "the"
        assertEquals(12, result.toShown(20)) // inside the cut address: where it was
        assertEquals(3, result.toShown(3))
    }

    // Math

    @Test
    fun `open inline math is held back, then shown as written`() {
        val text = "The area is \$\\pi r"
        val first = settleTail(text, nowMs = 0)
        assertEquals("The area is ", first.text)
        assertEquals(500L, first.releaseAtMs)

        val still = settleTail(text, nowMs = 499, previous = first.held)
        assertEquals("The area is ", still.text)

        val shown = settleTail(text, nowMs = 500, previous = still.held)
        assertSame(text, shown.text)
        assertNull(shown.releaseAtMs)
    }

    @Test
    fun `open display math is held back`() {
        assertEquals("", settled("\$\$\n\\frac{a}{b}"))
        assertEquals("", settled("\\[ x + y"))
        assertEquals("Then: ", settled("Then: \\( a + b"))
    }

    @Test
    fun `a price is not math`() {
        val text = "It costs \$5 and \$10 today"
        assertSame(text, settled(text))
    }

    // Structure

    @Test
    fun `a table header waits for its delimiter row`() {
        assertEquals("", settled("| a | b |"))
        assertEquals("", settled("| a | b |\n"))
        assertEquals("", settled("| a | b |\n|---|"))
        assertEquals("Intro\n", settled("Intro\n| a | b |"))
        for (table in listOf("| a | b |\n|---|---|", "| a | b |\n|---|---|\n", "| a | b |\n|---|---|\n| 1 | 2 |")) {
            assertSame(table, settled(table))
        }
    }

    @Test
    fun `a bare list, heading or quote marker waits for its text`() {
        for (marker in listOf("- ", "* ", "1. ", "12) ", "## ", "> ")) {
            assertEquals("marker \"$marker\"", "", settled(marker))
        }
        assertEquals("Intro line\n", settled("Intro line\n- "))
        val item = "- item"
        assertSame(item, settled(item))
    }

    @Test
    fun `a hold lasts half a second in all, and a new structure starts its own`() {
        val first = settleTail("| a | b |", nowMs = 0)
        assertNotNull(first.held)
        assertEquals("| a | b |", settleTail("| a | b |", nowMs = 500, previous = first.held).text)

        // A marker line further on is held from when it appears.
        val later = settleTail("Intro\n- ", nowMs = 1_000, previous = first.held)
        assertEquals("Intro\n", later.text)
        assertEquals(1_500L, later.releaseAtMs)
    }

    // Languages

    @Test
    fun `chinese, azerbaijani and russian close the same way`() {
        assertEquals("这是**重点**", settled("这是**重点"))
        assertEquals("Bu **çox vacib**", settled("Bu **çox vacib"))
        assertEquals("Это *важно*", settled("Это *важно"))
        for (done in listOf("这是**重点**内容", "Bu **çox vacib** məsələdir", "Это *важно* очень")) {
            assertSame(done, settled(done))
        }
    }

    // Properties

    @Test
    fun `text whose constructs are all closed is shown exactly as written`() {
        val complete = listOf(
            "Plain words.",
            "**bold** and *italic* and _under_ and ~~gone~~",
            "use `a**b` here",
            "See [docs](https://example.com) now",
            "Look ![a cat](https://x/a.png) here",
            "Area \$x^2\$ here",
            "\$\$x^2\$\$ done",
            "- item\n- **Key:** text",
            "## Title",
            "1. **Step one**: do this",
            "```\nprice \$5 and \$x\n```\nAfter",
            "这是**重点**，然后是*斜体*和`代码`。",
        )
        for (text in complete) assertSame(text, settled(text))
    }

    @Test
    fun `a list streamed word by word never shows an unpaired bold mark`() {
        val reply = "1. **Plan the work:** list what matters most.\n" +
            "2. **Measure it** with a *real* phone, not a guess.\n" +
            "3. **Ship** it - then `check **twice**`."
        val cuts = reply.indices.filter { reply[it].isWhitespace() }.flatMap { listOf(it, it + 1) } + reply.length
        for (end in cuts) {
            val shown = settled(reply.substring(0, end))
            assertEquals("backticks of \"$shown\"", 0, shown.count { it == '`' } % 2)
            assertEquals("bold marks of \"$shown\"", 0, pairs(shown, "**") % 2)
            assertTrue("a bare marker line in \"$shown\"", !shown.trimEnd().endsWith("\n2.") && !shown.trimEnd().endsWith("\n3."))
        }
    }

    @Test
    fun `chinese streamed a character at a time never shows an unpaired bold mark`() {
        val reply = "这是**重点**，然后是**另一个重点**。"
        for (end in 1..reply.length) {
            val shown = settled(reply.substring(0, end))
            assertEquals("bold marks of \"$shown\"", 0, pairs(shown, "**") % 2)
        }
    }
}
