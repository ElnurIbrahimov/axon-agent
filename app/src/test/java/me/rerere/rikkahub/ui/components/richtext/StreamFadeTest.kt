package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The per-frame fade finds the fresh words inside a paragraph; the caret breathes and sits at the end. */
class StreamFadeTest {

    @Test
    fun `fresh steps map onto the paragraph by distance from the end`() {
        // 30 characters streamed; the paragraph is the last 20 of them; steps at 10 and 20.
        val tail = StreamTail(listOf(RevealMark(10, 0), RevealMark(20, 140)), nowMs = 140, length = 30)
        val ranges = fadeRanges(textLength = 20, charsAfter = 0, tail = tail)
        assertEquals(listOf(FadeRange(0, 10, 0), FadeRange(10, 20, 140)), ranges)
    }

    @Test
    fun `a paragraph that ended before the fresh words has nothing to fade`() {
        val tail = StreamTail(listOf(RevealMark(40, 0)), nowMs = 0, length = 60)
        assertTrue(fadeRanges(textLength = 20, charsAfter = 30, tail = tail).isEmpty())
    }

    @Test
    fun `the caret breathes between 0_4 and full every 900ms`() {
        assertEquals(1f, caretAlpha(0), 0.001f)
        assertEquals(0.4f, caretAlpha(450), 0.001f)
        assertEquals(1f, caretAlpha(900), 0.001f)
        (0L..1800L step 37).forEach { assertTrue(caretAlpha(it) in 0.399f..1.001f) }
    }

    @Test
    fun `the caret belongs to the paragraph that ends the reply so far`() {
        val content = "First paragraph.\n\nLast one   \n"
        assertTrue(endsContent(content, content.indexOf("Last one") + "Last one".length))
        assertFalse(endsContent(content, "First paragraph.".length))
    }

    // B2: fresh steps are placed through where the source was drawn, not by distance from the end.

    @Test
    fun `a fresh word after bold fades exactly that word`() {
        // "**bold** word": "bold" (source 2..6) draws at 0..4, " " (8..9) at 4..5, "word" (9..13) at 5..9.
        val sources = SourceMap().apply {
            add(2, 6, 0, 4)
            add(8, 9, 4, 5)
            add(9, 13, 5, 9)
        }
        val stream = BlockStream(listOf(RevealMark(0, 0), RevealMark(9, 100)), end = 13, live = true)

        val ranges = stream.rangesIn(sources, nodeStart = 0, nodeEnd = 13, renderedLength = 9)

        assertEquals(listOf(FadeRange(0, 5, 0), FadeRange(5, 9, 100)), ranges)
    }

    @Test
    fun `an older range stays put when a long link arrives after it`() {
        val url = "https://example.com/" + "a".repeat(40)
        val source = "Read the [docs]($url) now"
        val linkText = source.indexOf("docs")
        val after = source.indexOf(" now")
        // "Read the " draws as itself, the link as "docs", then " now".
        val sources = SourceMap().apply {
            add(0, 9, 0, 9)
            add(linkText, linkText + 4, 9, 13)
            add(after, source.length, 13, 17)
        }
        val older = RevealMark(0, 0)
        val stream = BlockStream(listOf(older, RevealMark(9, 100)), end = source.length, live = true)

        val ranges = stream.rangesIn(sources, nodeStart = 0, nodeEnd = source.length, renderedLength = 17)

        assertEquals(FadeRange(0, 9, 0), ranges.first())
        assertEquals(FadeRange(9, 17, 100), ranges.last())
        // Matched by distance from the end, the old way, the link's 60-odd hidden characters
        // pushed the older step off the text entirely.
        val tail = StreamTail(listOf(older, RevealMark(9, 100)), nowMs = 100, length = source.length)
        assertTrue(fadeRanges(17, 0, tail).none { it.atMs == 0L && it.to > 0 })
    }

    @Test
    fun `steps past the paragraph's end never fade characters already shown`() {
        // The paragraph is source 0..11 ("Hello world"); a newer step at 20 belongs to text after it.
        val sources = SourceMap().apply { add(0, 11, 0, 11) }
        val stream = BlockStream(listOf(RevealMark(0, 0), RevealMark(20, 200)), end = 30, live = true)

        val ranges = stream.rangesIn(sources, nodeStart = 0, nodeEnd = 11, renderedLength = 11)

        assertEquals(listOf(FadeRange(0, 11, 0)), ranges)
    }

    @Test
    fun `a paragraph's source map is counted from its own start`() {
        // A paragraph starting at 40 of its block: offsets are relative to it.
        val sources = SourceMap(base = 40).apply {
            add(40, 45, 0, 5)
            add(47, 50, 5, 8)
        }
        assertEquals(0, sources.toRendered(0, 8))
        assertEquals(3, sources.toRendered(3, 8))
        assertEquals(5, sources.toRendered(6, 8)) // markup between pieces maps to the next piece
        assertEquals(6, sources.toRendered(8, 8))
        assertEquals(8, sources.toRendered(20, 8))
    }

    @Test
    fun `preprocessed math keeps reveal offsets on the right characters`() {
        // "a \(x\) b" is parsed as "a $x$ b": the \( ... \) pair is two characters shorter.
        val processed = preProcessMarkdownMapped("a \\(x\\) b")
        assertEquals("a \$x\$ b", processed.text)
        assertEquals(1, processed.offsets.toProcessed(1))
        assertEquals(6, processed.offsets.toProcessed(8))
        assertEquals(processed.text.length, processed.offsets.toProcessed(9))
    }

    @Test
    fun `a finished block keeps its fresh steps, an older block has none`() {
        val older = ShownBlock(start = 0, content = "Old paragraph.\n\n", nodes = emptyList(), contentStart = 0, live = false)
        val justDone = ShownBlock(start = 16, content = "Just finished.\n\n", nodes = emptyList(), contentStart = 16, live = false)
        val live = ShownBlock(start = 32, content = "Now", nodes = emptyList(), contentStart = 32, live = true)
        val tail = StreamTail(listOf(RevealMark(20, 0), RevealMark(32, 50)), nowMs = 50, length = 35)

        assertEquals(null, blockStreamFor(older, tail, MarkdownOffsets.IDENTITY, null))
        assertEquals(
            BlockStream(listOf(RevealMark(4, 0)), end = 16, live = false),
            blockStreamFor(justDone, tail, MarkdownOffsets.IDENTITY, null),
        )
        assertEquals(
            BlockStream(listOf(RevealMark(0, 50)), end = 3, live = true),
            blockStreamFor(live, tail, MarkdownOffsets.IDENTITY, null),
        )
        // The block being written gets a stream (for its caret) even with no fresh step.
        assertEquals(BlockStream(emptyList(), end = 3, live = true), blockStreamFor(live, null, MarkdownOffsets.IDENTITY, null))
    }

    @Test
    fun `a block entering while its reply streams fades in, one in a finished reply does not`() {
        assertEquals(0f, entranceStartAlpha(replyStreaming = true), 0f)
        assertEquals(1f, entranceStartAlpha(replyStreaming = false), 0f)
    }
}
