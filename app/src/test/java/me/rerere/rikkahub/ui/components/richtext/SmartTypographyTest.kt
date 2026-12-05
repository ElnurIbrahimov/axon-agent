package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Replies show ’ ‘ “ ” … – instead of typewriter marks; search and read-along still match. */
class SmartTypographyTest {

    private fun t(s: String, finished: Boolean = true) = smartTypography(s, null, null, finished)

    @Test
    fun `apostrophes and quotes become typeset by their neighbours`() {
        assertEquals("don’t", t("don't"))
        assertEquals("the cars’ wheels", t("the cars' wheels"))
        assertEquals("‘quoted’ word", t("'quoted' word"))
        assertEquals("she said “hi” now", t("she said \"hi\" now"))
        assertEquals("(“a”)", t("(\"a\")"))
    }

    @Test
    fun `a quote split into its own token uses the source around it`() {
        assertEquals("’", smartTypography("'", before = 'n', after = 't', lengthMayChange = false))
        assertEquals("“", smartTypography("\"", before = ' ', after = 'h', lengthMayChange = false))
    }

    @Test
    fun `ellipses and dashes only change in finished text`() {
        assertEquals("wait...", t("wait...", finished = false))
        assertEquals("wait…", t("wait..."))
        assertEquals("a – b", t("a -- b"))
        assertEquals("a --- b", t("a --- b"))
        assertEquals("x--y", t("x--y"))
        assertEquals("....", t("...."))
    }

    @Test
    fun `while streaming every change keeps the length`() {
        val s = "It's \"fine\" -- isn't it..."
        assertEquals(s.length, t(s, finished = false).length)
    }

    @Test
    fun `find in chat still matches a typed apostrophe`() {
        val marked = highlightMatches(AnnotatedString("I don’t know"), "don't", Color.Yellow, Color.Black)
        assertTrue(marked.spanStyles.any { it.item.background == Color.Yellow && it.start == 2 && it.end == 7 })
    }

    @Test
    fun `read-along finds a spoken piece in typeset text`() {
        val rendered = "It’s fine… really"
        assertEquals(0 until rendered.length, spokenRange(rendered, "It's fine... really"))
    }
}
