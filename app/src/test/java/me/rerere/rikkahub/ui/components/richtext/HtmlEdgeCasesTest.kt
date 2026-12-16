package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.buildAnnotatedString
import me.rerere.rikkahub.utils.stripMarkdown
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B9c: the edge cases the B6 reviews left of the one renderer. HTML in a quote or a list, a code
 * span in an HTML block, a table split by a blank line, words after a closing tag, a bare <img>,
 * deep nesting, lists with text outside their items, and the text read-along and find-in-chat
 * compare with what is drawn.
 */
class HtmlEdgeCasesTest {

    /** A reply's blocks as MarkdownBlock draws them (finished ones, then the one being written). */
    private fun blocksOf(text: String): List<ShownBlock> {
        val render = parseMarkdownRender(text)
        return render.finished.map { ShownBlock(it.start, it.text, it.tree.children, contentStart = it.start, live = false) } +
            listOfNotNull(render.live?.let { ShownBlock(it.start, it.content, it.nodes, contentStart = it.contentStart, live = true) })
    }

    private fun ShownBlock.ownText(): String = content.substring(start - contentStart)

    private fun firstHtmlBlock(node: ASTNode): ASTNode? =
        if (node.type == MarkdownElementTypes.HTML_BLOCK) node else node.children.firstNotNullOfOrNull { firstHtmlBlock(it) }

    // HTML inside a quote or a list

    @Test
    fun `an html block in a quote is read without the quote's marks`() {
        val text = "> <details open>\n> <summary>Quoted</summary>\n> Body text\n> </details>"
        val node = firstHtmlBlock(parseMarkdownTree(text))!!
        assertEquals("<details open>\n<summary>Quoted</summary>\nBody text\n</details>", htmlBlockText(node, text))
        val nested = "- item\n  - sub\n    <div>\n    Deep words\n    </div>"
        val inList = firstHtmlBlock(parseMarkdownTree(nested))!!
        assertFalse("an item's indent made it an indented code block", htmlBlockText(inList, nested).contains("    Deep words"))
    }

    // Code spans inside an HTML block

    @Test
    fun `a tag in a code span of an html block is code, not structure`() {
        val details = htmlParts("<details>\n<summary>Tip</summary>\nWrite `</details>` to end it.\n</details>").single() as HtmlElement
        assertTrue(details.closed)
        assertEquals(HtmlText("\nWrite `</details>` to end it.\n"), details.children.last())
        // Its runs are read the same way: the `</details>` in code closes nothing. (A start tag in
        // code would prove nothing here: the backtick after it is prose, so it opens nothing anyway.)
        val blocks = blocksOf("<details>\n<summary>Tip</summary>\nWrite `</details>` to end it.\n\nMore.\n\n</details>\n\nAfter.")
        val run = htmlRunsOf(blocks).single()
        assertEquals("</details>", blocks[run.to].ownText().trim())
        assertEquals("After.", blocks[run.to + 1].ownText().trim())
    }

    @Test
    fun `a lone backtick in a code cell pairs with nothing, so the table keeps its rows`() {
        // Drawn as before B9c: backticks in a <code> or <pre> body or in a tag are not counted.
        val html = "<table>\n<tr><td><code>`</code></td><td>backtick</td></tr>\n<tr><td><code>~</code></td><td>tilde</td></tr>\n" +
            "<tr><td>`x`</td><td>code</td></tr>\n</table>"
        val cells = htmlTableCells(htmlParts(html, finished = true).single() as HtmlElement)!!
        assertEquals(listOf("<code>`</code>", "backtick"), cells.header)
        assertEquals(listOf(listOf("<code>~</code>", "tilde"), listOf("`x`", "code")), cells.rows)
        // A <pre> whose body holds a lone backtick is still closed by its end tag: nothing stays open.
        assertTrue(htmlOpenBefore(blocksOf("<div>\n<pre>a ` b</pre>\nx `y` z\n</div>\n\nAfter.")).isEmpty())
    }

    @Test
    fun `a tag named inside a code span is code, and the cells around it stay cells`() {
        // `<code>` in backticks is a mention: the scan used to jump from it to the next real </code>,
        // so the backtick before it paired with a later one and the rows between became code.
        val table = "<table>\n<tr><td>`<code>`</td><td>starts inline code</td></tr>\n<tr><td>`</code>`</td><td>ends it</td></tr>\n</table>"
        val cells = htmlTableCells(htmlParts(table, finished = true).single() as HtmlElement)!!
        assertEquals(listOf("`<code>`", "starts inline code"), cells.header)
        assertEquals(listOf(listOf("`</code>`", "ends it")), cells.rows)
        val oneRow = htmlParts("<table><tr><td>`<code>`</td><td>ends with `</code>`</td></tr></table>", finished = true).single() as HtmlElement
        assertEquals(listOf("`<code>`", "ends with `</code>`"), htmlTableCells(oneRow)!!.header)
        // A key's lone backtick (Ctrl+`) pairs with nothing either.
        val keys = htmlParts(
            "<table><tr><td><kbd>Ctrl</kbd>+<kbd>`</kbd></td><td>terminal</td></tr><tr><td>`x`</td><td>code</td></tr></table>",
            finished = true,
        ).single() as HtmlElement
        assertEquals(listOf("<kbd>Ctrl</kbd>+<kbd>`</kbd>", "terminal"), htmlTableCells(keys)!!.header)
        assertEquals(listOf(listOf("`x`", "code")), htmlTableCells(keys)!!.rows)
    }

    // A table split by a blank line

    @Test
    fun `a table with a blank line between its rows is one table`() {
        val blocks = blocksOf("<table>\n<tr><th>Name</th><th>Score</th></tr>\n\n<tr><td>Ann</td><td>9</td></tr>\n</table>\n\nAfter.")
        val run = htmlRunsOf(blocks).single()
        assertEquals(0, run.from)
        assertEquals(1, run.to)
        val cells = htmlTableCells(run.parts.single() as HtmlElement)!!
        assertEquals(listOf("Name", "Score"), cells.header)
        assertEquals(listOf(listOf("Ann", "9")), cells.rows)
        // A table never closed holds nothing after it.
        assertTrue(htmlRunsOf(blocksOf("<table>\n<tr><td>a</td></tr>\n\nProse after a forgotten end tag.")).isEmpty())
    }

    @Test
    fun `text written in a table outside its cells is kept, to draw above it`() {
        val table = htmlParts("<table>Note: scores are out of 10.<tr><td>Ann</td><td>9</td></tr><colgroup></colgroup></table>").single() as HtmlElement
        assertEquals(listOf(HtmlText("Note: scores are out of 10.")), htmlOutsideCells(table))
        assertEquals(listOf("Ann", "9"), htmlTableCells(table)!!.header)
    }

    // Words after a closing tag in a paragraph

    @Test
    fun `words after the closing tag of a details are not inside it`() {
        val blocks = blocksOf("<details>\n<summary>More</summary>\n\nThe hidden part.</details> And the words after it.\n\nAfter.")
        val run = htmlRunsOf(blocks).single()
        assertEquals(1, run.to)
        val details = run.parts.first { it is HtmlElement } as HtmlElement
        assertTrue(details.closed)
        assertTrue(details.children.any { it is HtmlText && "The hidden part." in it.text })
        assertFalse(details.children.any { it is HtmlText && "words after" in it.text })
        assertEquals("And the words after it.", (run.parts.last() as HtmlText).text.trim())
        // A closer that ends its paragraph keeps the paragraph a block of the reply, as before.
        val plain = htmlRunsOf(blocksOf("<details>\n<summary>More</summary>\n\nThe hidden part.</details>\n\nAfter.")).single()
        assertTrue(HtmlBlockRef(1) in (plain.parts.single() as HtmlElement).children)
    }

    // A bare <img> or <progress>

    @Test
    fun `an img with no source alone in a block stays text, a progress with no value is an empty bar`() {
        assertEquals(listOf(HtmlText("<img>")), htmlParts("<img>", finished = true))
        assertEquals("img", (htmlParts("<img src=\"a.png\">", finished = true).single() as HtmlElement).name)
        // Valid HTML (a bar with no value yet): drawn as one, its end tag with it, never as text.
        assertEquals("progress", (htmlParts("<progress max=\"10\"></progress>", finished = true).single() as HtmlElement).name)
    }

    // Nesting past the cap

    @Test
    fun `the end tags of start tags kept as text past the depth cap stay text too`() {
        val parts = htmlParts("<div>".repeat(40) + "deep" + "</div>".repeat(40))
        var level = parts.single() as HtmlElement
        repeat(31) { level = level.children.single() as HtmlElement }
        assertEquals(listOf(HtmlText("<div>".repeat(8) + "deep" + "</div>".repeat(8))), level.children)
        assertTrue(level.closed)
    }

    // Written back as source

    @Test
    fun `a tag only ended by its parent's end is a mention, and is not given an end tag`() {
        val table = htmlParts("<table><tr><td>Use a <div> here</td></tr></table>").single() as HtmlElement
        assertEquals(listOf("Use a <div> here"), htmlTableCells(table)!!.header)
        // First in its cell with its end tag left out: structure, drawn as a browser draws it.
        val sloppy = htmlParts("<table><tr><td><div>Cell A</td></tr></table>").single() as HtmlElement
        assertEquals(listOf("<div>Cell A</div>"), htmlTableCells(sloppy)!!.header)
        // A <details> still being written inside a list is written back open, not shut.
        val list = htmlParts("<ul><li><details><summary>Steps</summary>First step").single() as HtmlElement
        assertEquals("- <details><summary>Steps</summary>First step", lowerToMarkdown(list))
    }

    // Lists

    @Test
    fun `a list keeps text outside its items, and a list written straight inside it`() {
        val list = htmlParts("<ul>\n  Intro:\n  <li>One</li>\n  <ul><li>Sub</li></ul>\n  <li>Two</li>\n</ul>").single() as HtmlElement
        assertEquals("Intro:\n\n- One\n  - Sub\n- Two", lowerToMarkdown(list))
    }

    // What read-along and find-in-chat compare

    @Test
    fun `the code of a pre is read as drawn, its character references read`() {
        assertEquals(
            "Code:\n\nif (a < b) x &= 1;\n\nDone.",
            htmlAsDrawn("Code:\n<pre><code>if (a &lt; b) x &amp;= 1;</code></pre>\nDone."),
        )
        assertTrue("Code:\n<pre>a &lt; b</pre>".stripMarkdown().contains("a < b"))
    }

    @Test
    fun `a tag mentioned in prose stays when a pair of its name is written elsewhere`() {
        assertEquals(
            "Wrap it in a <div> first.\n\n\nCentred\n",
            htmlAsDrawn("Wrap it in a <div> first.\n\n<div align=\"center\">Centred</div>"),
        )
        // A block tag that starts a line is closed by a later block.
        assertEquals("\n\n\nA\n\n\nBody.\n\n\n", htmlAsDrawn("<details>\n<summary>A</summary>\n\nBody.\n\n</details>"))
    }

    @Test
    fun `a search drawn on screen takes the drawn tags out in one pass, with no parse`() {
        assertEquals("x\ny", htmlTagsDropped("<b>x</b><br>y<!--c-->"))
        // A tag this renderer does not draw stays.
        assertEquals("List<String> here", htmlTagsDropped("List<String> here"))
        // The linear pass takes a mention out too (the parse keeps it, as the screen does): proof that
        // parseHtml = false does not go through the parse.
        assertEquals("Wrap it in a  first.", "Wrap it in a <div> first.".stripMarkdown(parseHtml = false))
        assertEquals("Wrap it in a <div> first.", "Wrap it in a <div> first.".stripMarkdown())
    }

    @Test
    fun `the read-as-drawn cache keeps at most 64 texts and 256,000 characters`() {
        AsDrawnCache.clear()
        for (n in 1..100) {
            assertEquals("Press Ctrl $n.", htmlAsDrawn("Press <kbd>Ctrl</kbd> $n.", cache = true))
            assertTrue("${AsDrawnCache.size} texts kept", AsDrawnCache.size <= AsDrawnCache.MAX_ENTRIES)
        }
        assertEquals(AsDrawnCache.MAX_ENTRIES, AsDrawnCache.size)
        AsDrawnCache.clear()
        val long = "x".repeat(50_000)
        for (n in 1..6) {
            htmlAsDrawn("<kbd>$n</kbd>$long", cache = true)
            assertTrue("${AsDrawnCache.keptChars} chars kept", AsDrawnCache.keptChars <= AsDrawnCache.MAX_CHARS)
        }
        assertTrue(AsDrawnCache.size in 1..2)
        // Uncached and streaming calls keep nothing.
        AsDrawnCache.clear()
        htmlAsDrawn("Press <kbd>Ctrl</kbd>.")
        htmlAsDrawn("Press <kbd>Ctrl</kbd>.", streaming = true, cache = true)
        assertEquals(0, AsDrawnCache.size)
    }

    @Test
    fun `read-aloud and find read html in a list item, and a pre mention, as the screen draws them`() {
        // In a list item the tags start after "- ", and its end tag comes blocks later: both drawn as structure.
        val inItem = htmlAsDrawn("- <details>\n  <summary>More</summary>\n\n  Hidden words.\n\n  </details>")
        assertFalse(inItem, inItem.contains("<details>") || inItem.contains("</details>") || inItem.contains("<summary>"))
        assertTrue(inItem.contains("Hidden words."))
        // "<pre>" in prose is a mention; the real one later is read as its code.
        assertEquals("Use a <pre> tag for code.\n\n\nx = 1\n", htmlAsDrawn("Use a <pre> tag for code.\n\n<pre>x = 1</pre>"))
        // One with no end tag yet is code to the end, as it is drawn.
        assertEquals("\nfor (a < b)\n", htmlAsDrawn("<pre>\nfor (a &lt; b)"))
    }

    // Settling a tag still being written

    @Test
    fun `a tag still being written is held whatever its attributes hold`() {
        // A backtick in an attribute read as an open code span, and the half-written tag showed.
        assertEquals("Tip: ", settleTail("Tip: <img alt=\"a`b\" src=\"https://img.exa", nowMs = 0).text)
        val afterWhole = settleTail("<span title=\"`\">x</span> then <img src=\"https://img.exa", nowMs = 0).text
        assertFalse(afterWhole, afterWhole.contains("<img"))
        // A malformed tag (its quote never closed) is not held: the rest of the reply shows.
        val malformed = "See <a href=\"https://x.com>docs</a> and the next sentences"
        assertEquals(malformed, settleTail(malformed, nowMs = 0).text)
        // A tag written over several lines is still held while it comes; a blank line ends it.
        assertEquals("Look: ", settleTail("Look: <img\n  src=\"https://img.exa", nowMs = 0).text)
        val pastBlank = "Look: <img\n\nThe next paragraph"
        assertEquals(pastBlank, settleTail(pastBlank, nowMs = 0).text)
    }

    // Inline tags with no partner

    @Test(timeout = 10_000)
    fun `many inline tags with no partner are read in one pass`() {
        // Each one looked for its partner to the end of the paragraph: k tags, k²/2 reads (200 million
        // here; 10,000 tags already took 7 s on a laptop). One pass reads them well inside the timeout.
        val text = "<b>x ".repeat(20_000) + "end"
        val paragraph = parseMarkdownTree(text).children.first()
        val drawn = buildAnnotatedString {
            appendInlineChildren(paragraph.children, text, lightColorScheme(), InlineHtmlContext(Color.Blue, lonesAreText = true)) { node ->
                append(text.substring(node.startOffset, node.endOffset))
            }
        }
        assertTrue(drawn.text.endsWith("end"))
        assertFalse(drawn.text.contains("<b>"))
    }

    @Test
    fun `inline tags pair as they nest`() {
        fun tag(name: String, closing: Boolean = false) = InlineHtmlTag(name, closing)
        val tags = arrayOf(tag("b"), tag("b"), null, tag("b", closing = true), tag("i"), tag("b", closing = true), tag("i", closing = true))
        assertEquals(listOf(5, 3, -1, -1, 6, -1, -1), matchingCloses(tags).toList())
    }

    // A reply's finished blocks are read once

    @Test
    fun `the runs and open tags of finished blocks are kept from one parse to the next, and read the same`() {
        val reply = "Intro.\n\n<details>\n<summary>A</summary>\n\nInside.\n\n</details>\n\n<div align=\"center\">\n\nCentred.</div>\n\n" +
            "<table>\n<tr><td>a</td></tr>\n\n<tr><td>b</td></tr>\n</table>\n\nThe end is being written now"
        val memo = HtmlScanMemo()
        var kept: HtmlRun? = null
        for (length in 1..reply.length) {
            val blocks = blocksOf(reply.substring(0, length))
            val runs = htmlRunsOf(blocks, streaming = true, memo = memo)
            val fresh = htmlRunsOf(blocks, streaming = true)
            assertEquals("at $length", fresh.map { Triple(it.from, it.to, it.parts) }, runs.map { Triple(it.from, it.to, it.parts) })
            assertEquals("at $length", htmlOpenBefore(blocks, streaming = true), htmlOpenBefore(blocks, streaming = true, memo = memo))
            val details = runs.firstOrNull()?.takeIf { it.to < blocks.lastIndex && blocks.last().live && length > reply.indexOf("Centred") }
            if (details != null) {
                // Finished and closed: the same run, not built again.
                if (kept != null) assertSame("at $length", kept, details)
                kept = details
            }
        }
    }

    @Test
    fun `a details still being written is read on each tick only past its last finished block`() {
        val body = (1..40).joinToString("") { "Point $it of the hidden notes.\n\n" }
        val reply = "<details>\n<summary>Notes</summary>\n\n" + body + "<table>\n<tr><td>x</td></tr>\n</table>\n\nThe last point is being writ"
        val memo = HtmlScanMemo()
        val warm = reply.indexOf("Point 30")
        for (length in 1..reply.length) {
            val blocks = blocksOf(reply.substring(0, length))
            val before = memo.blocksRead
            val runs = htmlRunsOf(blocks, streaming = true, memo = memo)
            val read = memo.blocksRead - before
            assertEquals("at $length", htmlRunsOf(blocks, streaming = true).map { Triple(it.from, it.to, it.parts) }, runs.map { Triple(it.from, it.to, it.parts) })
            // The whole run (40 blocks and more) used to be read and built again on every tick.
            if (length > warm) assertTrue("at $length the scan read $read blocks", read <= 6)
        }
    }
}
