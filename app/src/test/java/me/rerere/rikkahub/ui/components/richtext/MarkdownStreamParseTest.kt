package me.rerere.rikkahub.ui.components.richtext

import org.intellij.markdown.ast.ASTNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R9.2: a streaming reply was re-parsed whole on every tick, and each finished block was parsed
 * again on the main thread when drawn. The parse now hands every finished block over parsed and
 * re-parses only the tail while the reply grows.
 */
class MarkdownStreamParseTest {

    private val reply: String = buildString {
        append("# Plan\n\n")
        repeat(30) { i ->
            append("Paragraph $i explains one more step of the plan in plain words, long enough to matter.\n\n")
            if (i % 7 == 3) append("- point a of $i\n- point b of $i\n\n")
            if (i % 9 == 5) append("| a | b |\n| - | - |\n| $i | x |\n\n")
            if (i % 10 == 8) append("## Part $i\n\n")
        }
        append("```kotlin\n")
        repeat(20) { append("val line$it = compute($it) // the code keeps streaming\n") }
        append("```\n\nThe end.")
    }

    /** The blocks the reply draws, as text: finished ones, then the one still being written. */
    private fun MarkdownRender.blockTexts(text: String): List<String> =
        finished.map { it.text } + listOfNotNull(live?.let { text.substring(it.start) })

    /** How the whole reply splits when parsed at once (the old path). */
    private fun wholeSplit(text: String): List<String> =
        topLevelBlocks(parseMarkdownTree(text).children, text.length).map { text.substring(it.start, it.end) }

    private fun stream(text: String, step: Int, state: MarkdownStreamState, parse: (String) -> ASTNode): MarkdownRender {
        var last = MarkdownRender.EMPTY
        var end = step
        while (true) {
            last = parseMarkdownRender(text.substring(0, end.coerceAtMost(text.length)), state, parse)
            if (end >= text.length) return last
            end += step
        }
    }

    @Test
    fun `a streamed reply draws the same blocks as a reply parsed at once`() {
        val state = MarkdownStreamState()
        val streamed = stream(reply, 37, state, ::parseMarkdownTree)
        assertEquals(wholeSplit(reply), streamed.blockTexts(reply))
        assertEquals(wholeSplit(reply), parseMarkdownRender(reply).blockTexts(reply))
        // Every finished block arrives parsed from its own text.
        streamed.finished.forEach { piece ->
            assertEquals(piece.text.length, piece.tree.endOffset)
            assertEquals(piece.text, reply.substring(piece.start, piece.start + piece.text.length))
        }
    }

    @Test
    fun `streaming re-parses only the tail, not the whole reply every tick`() {
        var parsedChars = 0L
        val counting: (String) -> ASTNode = { text -> parsedChars += text.length; parseMarkdownTree(text) }
        stream(reply, 30, MarkdownStreamState(), counting)
        // Re-parsing the whole reply on every 30-character tick costs about length^2 / 60
        // characters (here ~300k); the tail parse stays a small multiple of the length.
        assertTrue("parsed $parsedChars chars for a ${reply.length}-char reply", parsedChars < reply.length * 25L)
    }

    @Test
    fun `an edit that is not an append re-parses the prefix`() {
        val state = MarkdownStreamState()
        parseMarkdownRender(reply, state)
        val edited = reply.replaceFirst("Paragraph 0", "Opening paragraph")
        assertEquals(wholeSplit(edited), parseMarkdownRender(edited, state).blockTexts(edited))
    }

    @Test
    fun `a streamed reply with html in it draws the same blocks as one parsed at once`() {
        // B6: HTML used to flag the whole reply for a second renderer; its blocks are now drawn
        // like any other, from the same parse.
        val withHtml = reply
            .replaceFirst("Paragraph 2 ", "Paragraph <span style=\"color:red\">2</span> ")
            .replaceFirst("Paragraph 4 ", "<details>\n<summary>More</summary>\n\nParagraph 4 ")
            .replaceFirst("Paragraph 6 ", "</details>\n\nParagraph 6 ")
        val streamed = stream(withHtml, 50, MarkdownStreamState(), ::parseMarkdownTree)
        assertEquals(wholeSplit(withHtml), streamed.blockTexts(withHtml))
    }

    @Test
    fun `a comment or a pre block with blank lines in it is never split`() {
        // B6 fix round 1: split at a blank line inside the comment, its second half was drawn as a
        // paragraph ("remember to cite -->"), and kept that way as the reply grew.
        val intro = "Intro paragraph that is long enough to stay. ".repeat(14) + "\n\n"
        for (reply in listOf(
            intro + "<!-- Draft notes:\n\nremember to cite -->\n\nFinal answer.",
            intro + "<pre>\nline one\n\nline two\n</pre>\n\nFinal answer.",
        )) {
            val streamed = stream(reply, 7, MarkdownStreamState(), ::parseMarkdownTree)
            assertEquals(wholeSplit(reply), streamed.blockTexts(reply))
        }
        // While the comment is open the stable part ends before it, as for an open fence.
        val open = intro + "<!-- Draft notes:\n\nremember"
        assertEquals(-1, lastStableBoundary(open))
        assertEquals(intro.length, lastStableBoundary(open, beforeOpenFence = true))
        assertEquals(open.length + 6, lastStableBoundary("$open -->\n\nNext"))
    }

    @Test
    fun `an open code fence at the end leaves the reply before it stable`() {
        val text = "Intro paragraph that is long enough to stay. ".repeat(20) + "\n\n```kotlin\nval a = 1\n"
        val boundary = lastStableBoundary(text, beforeOpenFence = true)
        assertTrue(text.substring(boundary).startsWith("```kotlin"))
        assertEquals(-1, lastStableBoundary(text))
    }
}
