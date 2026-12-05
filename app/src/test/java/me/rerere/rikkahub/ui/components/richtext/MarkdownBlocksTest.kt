package me.rerere.rikkahub.ui.components.richtext

import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.Assert.assertEquals
import org.junit.Test

/** A reply splits into blocks that can be drawn on their own and that cover all of it. */
class MarkdownBlocksTest {

    private val parser = MarkdownParser(GFMFlavourDescriptor())

    private fun blocks(text: String) =
        topLevelBlocks(parser.buildMarkdownTreeFromString(text).children, text.length).map { text.substring(it.start, it.end) }

    @Test
    fun `each block keeps the blank lines after it and the blocks cover the whole text`() {
        val text = listOf("First paragraph.", "", "## A heading", "", "- one", "- two", "", "Last words").joinToString("\n")
        val parts = blocks(text)
        assertEquals(text, parts.joinToString(""))
        assertEquals("First paragraph.\n\n", parts.first())
        assertEquals("Last words", parts.last())
    }

    @Test
    fun `a code block stays one block`() {
        val text = listOf("Intro", "", "```kotlin", "val a = 1", "", "val b = 2", "```", "", "Outro").joinToString("\n")
        val parts = blocks(text)
        assertEquals(3, parts.size)
        assertEquals(listOf("```kotlin", "val a = 1", "", "val b = 2", "```", "", "").joinToString("\n"), parts[1])
    }
}
