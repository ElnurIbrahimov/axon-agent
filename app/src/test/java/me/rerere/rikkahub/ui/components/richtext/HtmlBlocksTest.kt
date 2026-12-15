package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import me.rerere.rikkahub.utils.stripMarkdown
import org.junit.Test

/**
 * B6: HTML in a reply is read by MarkdownBlock itself. Which tags it draws, what stays text, how a
 * <details> written over several blocks holds them, and what a styled <span> or <font> asks for.
 */
class HtmlBlocksTest {

    /** A reply's blocks as MarkdownBlock draws them (finished ones, then the one being written). */
    private fun blocksOf(text: String): List<ShownBlock> {
        val render = parseMarkdownRender(text)
        return render.finished.map { ShownBlock(it.start, it.text, it.tree.children, contentStart = it.start, live = false) } +
            listOfNotNull(render.live?.let { ShownBlock(it.start, it.content, it.nodes, contentStart = it.contentStart, live = true) })
    }

    private fun ShownBlock.ownText(): String = content.substring(start - contentStart)

    // MD1

    @Test
    fun `a tag this renderer does not draw shows as text`() {
        listOf("<String>", "<b and c>", "<aside>", "</aside>", "<T>").forEach {
            assertTrue(it, htmlTagShowsAsText(it))
        }
    }

    @Test
    fun `line breaks, comments, styles and tags drawn as blocks do not show as text`() {
        listOf(
            "<br>", "<br/>", "<!-- note -->", "<sup>", "</kbd>", "<span style=\"color:red\">", "</span>",
            "<font color=\"red\">", "<details>", "</summary>", "<img src=\"a.png\">", "<progress value=\"1\">", "<hr>",
            "<div align=\"center\">", "</p>", "<center>", "<figure>",
        ).forEach {
            assertFalse(it, htmlTagShowsAsText(it))
        }
    }

    @Test
    fun `a drawn tag in prose is structure only as one side of a pair, or as the end of one opened above`() {
        fun paragraph(text: String) = parseMarkdownTree(text).children.first()
        val lone = "Then wrap it in a <div> first, and a <table> is slow."
        assertEquals(emptySet<Int>(), structuralHtmlTags(paragraph(lone), lone, HashMap()))
        val pair = "A <p>short</p> note."
        assertEquals(setOf(pair.indexOf("<p>"), pair.indexOf("</p>")), structuralHtmlTags(paragraph(pair), pair, HashMap()))
        val closer = "The hidden part.</details>"
        val open = hashMapOf("details" to 1)
        assertEquals(setOf(closer.indexOf("</details>")), structuralHtmlTags(paragraph(closer), closer, open))
        assertTrue("the open <details> is used up", open.isEmpty())
        val stray = "The end.</div>"
        assertEquals(emptySet<Int>(), structuralHtmlTags(paragraph(stray), stray, HashMap()))
        assertTrue(isDrawnHtmlTag("<div>"))
        assertFalse(isDrawnHtmlTag("<String>"))
    }

    @Test
    fun `an image needs a source and a progress bar a value to be drawn in a paragraph`() {
        assertEquals("img", inlineHtmlWidget("<img src=\"a.png\">")?.name)
        assertEquals("progress", inlineHtmlWidget("<progress value=\"3\" max=\"10\">")?.name)
        assertNull(inlineHtmlWidget("<img>"))
        assertNull(inlineHtmlWidget("<progress>"))
        assertNull(inlineHtmlWidget("</progress>"))
    }

    @Test
    fun `a reply knows which drawn tags its html left open before each block`() {
        val open = htmlOpenBefore(blocksOf("<div align=\"center\">\n\nCentred text.</div>\n\nAfter."))
        assertEquals(OpenHtml.NONE, open[0])
        assertEquals(mapOf("div" to 1), open[1].counts)
        assertEquals("the paragraph's </div> ended it", OpenHtml.NONE, open[2])
        assertTrue(htmlOpenBefore(blocksOf("No html here.\n\nNone at all.")).isEmpty())
    }

    @Test
    fun `a finished block that starts with a lone tag and prose reads as text`() {
        assertEquals(listOf(HtmlText("<table> is slow.")), htmlParts("<table> is slow.", finished = true))
        assertEquals(listOf(HtmlText("<div> is a block element.")), htmlParts("<div> is a block element.", finished = true))
        // Still being written, the same tag may yet be closed.
        assertEquals("table", (htmlParts("<table> is slow.").single() as HtmlElement).name)
        // A tag alone on its line (its content below) is structure even when finished.
        assertEquals("div", (htmlParts("<div align=\"center\">\n  <img src=\"a.png\">", finished = true).single() as HtmlElement).name)
    }

    @Test
    fun `a span or a font is an inline tag that carries its look`() {
        val span = inlineHtmlTag("<span style=\"color:#ff0000\">")!!
        assertEquals("span", span.name)
        assertFalse(span.closing)
        assertEquals(Color(0xFFFF0000), htmlTagSpanStyle(span.name, htmlAttributes(span.attrs))?.color)
        assertTrue(inlineHtmlTag("</font>")!!.closing)
        assertNull(inlineHtmlTag("<String>"))
        assertNull(inlineHtmlTag("<b and c>"))
    }

    // MD2: the pieces of an HTML block

    @Test
    fun `a details block reads as its summary and the Markdown after it`() {
        val details = htmlParts("<details>\n<summary>Show answer</summary>\nThe answer is **42**.\n</details>").single() as HtmlElement
        assertEquals("details", details.name)
        val summary = details.children.single { it is HtmlElement } as HtmlElement
        assertEquals("summary", summary.name)
        assertEquals("Show answer", summary.children.toHtmlSource())
        assertEquals(HtmlText("\nThe answer is **42**.\n"), details.children.last())
    }

    @Test
    fun `any other tag stays in the text, comments and stray end tags are left out`() {
        assertEquals(listOf(HtmlText("<aside>\n**Title**\n</aside>")), htmlParts("<aside>\n**Title**\n</aside>"))
        assertEquals(listOf(HtmlText("a  b")), htmlParts("a <!-- note --> b</td>"))
        assertEquals(emptyList<HtmlPart>(), htmlParts("<!-- a comment still being writ"))
    }

    @Test
    fun `layout tags hold their content, centred when they ask to be`() {
        val div = htmlParts("<div align=\"center\">\n  <img src=\"logo.png\" alt=\"Logo\">\n</div>").single() as HtmlElement
        assertEquals("div", div.name)
        assertTrue(div.centered())
        assertEquals("img", (div.children.single { it is HtmlElement } as HtmlElement).name)
        assertTrue((htmlParts("<center>x</center>").single() as HtmlElement).centered())
        assertTrue((htmlParts("<p style=\"text-align: center\">x</p>").single() as HtmlElement).centered())
        assertFalse((htmlParts("<section>x</section>").single() as HtmlElement).centered())
        // An opening layout tag on a block of its own (its content in the blocks after it) draws nothing.
        assertTrue(htmlParts("<div align=\"center\">").drawsNothing())
        assertFalse(htmlParts("<p>words</p>").drawsNothing())
    }

    @Test
    fun `a details knows whether its end tag has come`() {
        assertFalse((htmlParts("<details>\n<summary>Steps</summary>\nFirst step").single() as HtmlElement).closed)
        assertTrue((htmlParts("<details>\n<summary>Steps</summary>\nFirst step\n</details>").single() as HtmlElement).closed)
    }

    @Test
    fun `an html table reads its cells as Markdown source`() {
        val html = "<table>\n<thead><tr><th>Name</th><th>Score</th></tr></thead>\n<tbody>\n" +
            "<tr><td>**Alice**</td><td>90</td></tr>\n<tr><td>Bob<br>Jr</td></tr>\n</tbody>\n</table>"
        val cells = htmlTableCells(htmlParts(html).single() as HtmlElement)!!
        assertEquals(listOf("Name", "Score"), cells.header)
        assertEquals(listOf(listOf("**Alice**", "90"), listOf("Bob<br>Jr", "")), cells.rows)
        assertEquals("| Name | Score |\n| --- | --- |\n| **Alice** | 90 |\n| Bob<br>Jr |  |", gfmTable(cells.header, cells.rows))
    }

    @Test
    fun `rows and cells end where the next one starts, and a table being written ends with its text`() {
        val cells = htmlTableCells(htmlParts("<table><tr><th>Name<th>Score<tr><td>Ann<td>9").single() as HtmlElement)!!
        assertEquals(listOf("Name", "Score"), cells.header)
        assertEquals(listOf(listOf("Ann", "9")), cells.rows)
    }

    @Test
    fun `a progress bar is value over max, max 1 when not written`() {
        assertEquals(0.3f, progressFraction(mapOf("value" to "30", "max" to "100")), 1e-6f)
        assertEquals(0.5f, progressFraction(mapOf("value" to "0.5")), 1e-6f)
        assertEquals(1f, progressFraction(mapOf("value" to "250", "max" to "100")), 1e-6f)
        assertEquals(0f, progressFraction(emptyMap()), 1e-6f)
    }

    @Test
    fun `attributes are read quoted, single-quoted or bare`() {
        assertEquals(
            mapOf("src" to "a.png?x=1&y=2", "alt" to "A chart", "width" to "200"),
            htmlAttributes(" src=\"a.png?x=1&amp;y=2\" alt='A chart' WIDTH=200"),
        )
    }

    // MD2: a <details> over several blocks

    @Test
    fun `a details written the GitHub way holds the blocks up to its end tag`() {
        val blocks = blocksOf("Intro.\n\n<details>\n<summary>Show answer</summary>\n\nThe answer is **42**.\n\n- one\n- two\n\n</details>\n\nAfter.")
        val run = htmlRunsOf(blocks).single()
        assertEquals(1, run.from)
        assertEquals("</details>", blocks[run.to].ownText().trim())
        assertEquals("After.", blocks[run.to + 1].ownText().trim())
        val details = run.parts.single { it is HtmlElement } as HtmlElement
        assertEquals(listOf(HtmlBlockRef(2), HtmlBlockRef(3)), details.children.filterIsInstance<HtmlBlockRef>())
    }

    @Test
    fun `a details still being written holds every block after it`() {
        val blocks = blocksOf("<details>\n<summary>Steps</summary>\n\nFirst step.\n\nSecond step is being wri")
        val run = htmlRunsOf(blocks).single()
        assertEquals(0, run.from)
        assertEquals(blocks.lastIndex, run.to)
    }

    @Test
    fun `a details closed in its own block, or at the end of a paragraph, holds nothing after it`() {
        assertTrue(htmlRunsOf(blocksOf("<details>\n<summary>A</summary>\nBody\n</details>\n\nAfter.")).isEmpty())
        val blocks = blocksOf("<details>\n<summary>A</summary>\n\nThe body.</details>\n\nAfter.")
        val run = htmlRunsOf(blocks).single()
        assertEquals(1, run.to)
        assertTrue("the paragraph's </details> closed it", (run.parts.single { it is HtmlElement } as HtmlElement).closed)
    }

    @Test
    fun `a details tag inside code opens and closes nothing`() {
        val blocks = blocksOf(
            "<details>\n<summary>A</summary>\n\n```html\n</details>\n```\n\nUse `</details>` to end it.\n\n</details>\n\nAfter.",
        )
        val run = htmlRunsOf(blocks).single()
        assertEquals("</details>", blocks[run.to].ownText().trim())
    }

    // B6 fix round 1

    /** Every element under [parts], depth first. */
    private fun elements(parts: List<HtmlPart>): List<HtmlElement> =
        parts.filterIsInstance<HtmlElement>().flatMap { listOf(it) + elements(it.children) }

    private fun depth(parts: List<HtmlPart>): Int =
        parts.filterIsInstance<HtmlElement>().maxOfOrNull { 1 + depth(it.children) } ?: 0

    @Test
    fun `a lone tag at the start of a block inside a details is text, and the blocks after it stay in it`() {
        val blocks = blocksOf(
            "<details>\n<summary>Notes</summary>\n\n<table> is slow on phones.\n\nUse a list instead.\n\n</details>\n\nAfter.",
        )
        val details = htmlRunsOf(blocks).single().parts.single { it is HtmlElement } as HtmlElement
        assertTrue(details.children.any { it is HtmlText && it.text.trim() == "<table> is slow on phones." })
        assertTrue("the next block is still in the <details>", HtmlBlockRef(2) in details.children)
        assertTrue("no table swallowed it", elements(details.children).none { it.name == "table" })
    }

    @Test
    fun `blocks written inside a cell of a details stay in the cell`() {
        val blocks = blocksOf(
            "<details open>\n<summary>S</summary>\n<table><tr><td>\n\nCell paragraph.\n\n</td></tr></table>\n\n</details>",
        )
        val cell = elements(htmlRunsOf(blocks).single().parts).single { it.name == "td" }
        assertTrue(HtmlBlockRef(1) in cell.children)
    }

    @Test
    fun `headings, lists, code and quotes written in html are drawn as the markdown they stand for`() {
        fun lowered(html: String) = lowerToMarkdown(htmlParts(html).single() as HtmlElement)
        assertEquals("## Project <b>X</b>", lowered("<h2 align=\"center\">Project <b>X</b></h2>"))
        assertEquals(
            "- One\n- Two\n  1. Sub",
            lowered("<ul>\n  <li>One</li>\n  <li>Two\n    <ol><li>Sub</li></ol>\n  </li>\n</ul>"),
        )
        assertEquals("3. Three\n4. Four", lowered("<ol start=\"3\"><li>Three<li>Four</ol>"))
        assertEquals(
            "```kotlin\nval a = 1 < 2 && <div>\n```",
            lowered("<pre><code class=\"language-kotlin\">val a = 1 &lt; 2 &amp;&amp; <div></code></pre>"),
        )
        assertEquals("> Quoted words\n> more", lowered("<blockquote>\n  Quoted words\n  more\n</blockquote>"))
        assertTrue((htmlParts("<h1 align=\"center\">Logo</h1>").single() as HtmlElement).centered())
    }

    @Test
    fun `deep nesting is capped, and its text is kept`() {
        val parts = htmlParts("<div>".repeat(40) + "deep" + "</div>".repeat(40))
        assertEquals(32, depth(parts))
        assertTrue(parts.toHtmlSource().contains("deep"))
    }

    @Test
    fun `a tag with a giant attribute list is text, not a regex hang`() {
        val giant = "<span " + (1..100).joinToString(" ") { "a$it=\"x\"" } + ">"
        assertNull(htmlTagParts(giant))
        assertEquals(listOf(HtmlText(giant + " text")), htmlParts(giant + " text"))
    }

    @Test
    fun `sizes are clamped as tags nest, and faint text colours are ignored`() {
        val text = "<span style=\"font-size:3em\"><span style=\"font-size:3em\">x</span></span>"
        val paragraph = parseMarkdownTree(text).children.first()
        val drawn = buildAnnotatedString {
            appendInlineChildren(paragraph.children, text, lightColorScheme(), InlineHtmlContext(Color.Blue, lonesAreText = true)) { node ->
                append(text.substring(node.startOffset, node.endOffset))
            }
        }
        assertEquals("x", drawn.text)
        val scale = drawn.spanStyles.filter { it.item.fontSize.isEm }.fold(1f) { acc, span -> acc * span.item.fontSize.value }
        assertTrue("x is drawn at ${scale}em", scale <= 3f + 1e-4f)
        assertNull(cssSpanStyle("color: rgba(0, 0, 0, 0.1)"))
        assertNull(htmlTagSpanStyle("font", mapOf("color" to "#0000001A")))
        assertEquals(Color(0xFFFF0000), cssSpanStyle("color: rgba(255, 0, 0, 0.9); x: y")?.color?.copy(alpha = 1f))
    }

    @Test
    fun `a lone span, font or link in finished text is a mention, shown as written`() {
        val text = "Wrap it in a <span> first, then <a href=\"https://example.com\">the site</a>."
        val paragraph = parseMarkdownTree(text).children.first()
        fun draw(lonesAreText: Boolean) = buildAnnotatedString {
            appendInlineChildren(paragraph.children, text, lightColorScheme(), InlineHtmlContext(Color.Blue, lonesAreText)) { node ->
                append(text.substring(node.startOffset, node.endOffset))
            }
        }
        assertEquals("Wrap it in a <span> first, then the site.", draw(lonesAreText = true).text)
        // Still being written: its partner may be coming.
        assertEquals("Wrap it in a  first, then the site.", draw(lonesAreText = false).text)
        val link = draw(lonesAreText = true).getLinkAnnotations(0, text.length).single()
        assertEquals("https://example.com", (link.item as androidx.compose.ui.text.LinkAnnotation.Url).url)
    }

    @Test
    fun `read-along and find-in-chat read the words as drawn, without the tags it hides`() {
        assertEquals("Press Ctrl to copy.", "Press <kbd>Ctrl</kbd> to copy.".stripMarkdown())
        assertEquals("A red word.", "A <span style=\"color:red\">red</span> word.".stripMarkdown())
        assertEquals("Use List<String>, or wrap it in a <div>.", "Use List<String>, or wrap it in a <div>.".stripMarkdown())
        assertEquals("Shown", "<!-- hidden -->Shown".stripMarkdown())
        assertTrue(spokenRange("Press Ctrl to copy.", "Press <kbd>Ctrl</kbd> to copy.".stripMarkdown()) != null)
    }

    // B6 fix round 2

    @Test
    fun `a pre whose code tag has no end yet is kept as code, not a crash`() {
        // A reply stopped (or stalled past the hold) inside `<pre><code class="x"`: drawing it threw.
        val pre = htmlParts("<pre><code class=\"x\"").single() as HtmlElement
        assertEquals("```\n<code class=\"x\"\n```", lowerToMarkdown(pre))
    }

    @Test
    fun `an unterminated comment mentioned in prose keeps the rest of the message`() {
        assertEquals(
            "Use <!-- to start a comment, then Ctrl and more words.",
            "Use <!-- to start a comment, then <kbd>Ctrl</kbd> and more words.".stripMarkdown(),
        )
        assertEquals("A  b", htmlAsDrawn("A <!-- note --> b"))
        // At the start of a line while the reply is written, it is a comment still coming.
        assertEquals("Done.\n\n", htmlAsDrawn("Done.\n\n<!-- draft notes", streaming = true))
        assertEquals("Done.\n\n<!-- draft notes", htmlAsDrawn("Done.\n\n<!-- draft notes"))
    }

    @Test
    fun `a link's address has its character references read`() {
        val text = "See <a href=\"https://x.example/?a=1&amp;b=2&#38;c=3&#x26;d=4\">the site</a>."
        val paragraph = parseMarkdownTree(text).children.first()
        val drawn = buildAnnotatedString {
            appendInlineChildren(paragraph.children, text, lightColorScheme(), InlineHtmlContext(Color.Blue, lonesAreText = true)) { node ->
                append(text.substring(node.startOffset, node.endOffset))
            }
        }
        val link = drawn.getLinkAnnotations(0, drawn.length).single().item as androidx.compose.ui.text.LinkAnnotation.Url
        assertEquals("https://x.example/?a=1&b=2&c=3&d=4", link.url)
    }

    // Styled <span> and <font>

    @Test
    fun `a span's style and a font's attributes give its look`() {
        val span = htmlTagSpanStyle("span", htmlAttributes(" style=\"color: #f00; font-weight: bold; text-decoration: underline\""))!!
        assertEquals(Color(0xFFFF0000), span.color)
        assertEquals(FontWeight.Bold, span.fontWeight)
        assertEquals(TextDecoration.Underline, span.textDecoration)
        val font = htmlTagSpanStyle("font", htmlAttributes(" color=\"blue\" size=\"5\""))!!
        assertEquals(Color(0xFF0000FF), font.color)
        assertEquals(1.5f.em, font.fontSize)
        assertNull(htmlTagSpanStyle("span", htmlAttributes(" class=\"x\"")))
    }

    @Test
    fun `colours read as CSS writes them, and sizes stay readable`() {
        assertEquals(Color(128, 16, 32), cssColor("rgb(128, 16, 32)"))
        assertEquals(Color(255, 0, 0, 128), cssColor("rgba(255,0,0,0.5)"))
        assertEquals(Color(0xFF008000), cssColor("Green"))
        assertNull(cssColor("#12"))
        assertNull(cssColor("not-a-colour"))
        assertEquals(40.sp, cssFontSize("100px"))
        assertEquals(1.5f.em, cssFontSize("150%"))
        assertEquals(1.2f.em, cssFontSize("large"))
    }
}
