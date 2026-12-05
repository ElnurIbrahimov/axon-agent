package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.ui.theme.ReadingSpacing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The typesetting bundle's rules: list ink, rule spacing, maths line pitch, citation pill room. */
class TypesettingRulesTest {

    private val ink = Color(0xFF2B2A27)
    private val muted = Color(0xFF68645B)

    @Test
    fun `a list number is content and keeps the text's ink, a bullet steps back`() {
        assertEquals(ink, listMarkerInk(ordered = true, ink = ink, muted = muted))
        assertEquals(muted.copy(alpha = 0.55f), listMarkerInk(ordered = false, ink = ink, muted = muted))
    }

    @Test
    fun `a rule sits centred in its gap`() {
        // The block above leaves its own gap; the rule adds the rest, so both sides read RULE_GAP.
        assertEquals(RULE_GAP, ReadingSpacing.block + ruleTopPadding(hasBlockBefore = true))
        assertEquals(0.dp, ruleTopPadding(hasBlockBefore = false))
    }

    @Test
    fun `a paragraph keeps its pitch while its formulas fit a line`() {
        assertTrue(formulasFitLine(listOf(18.sp, 24.sp), lineHeight = 26.sp))
        assertTrue(formulasFitLine(emptyList(), lineHeight = 26.sp))
        // A fraction taller than the line needs the free line height, or it draws over its neighbours.
        assertFalse(formulasFitLine(listOf(18.sp, 34.sp), lineHeight = 26.sp))
        assertFalse(formulasFitLine(listOf(1.em), lineHeight = 26.sp))
        assertFalse(formulasFitLine(listOf(18.sp), lineHeight = 1.4.em))
    }

    @Test
    fun `a citation pill makes room for its favicon and stays inline-sized`() {
        // One letter (6.6 + 34 = 40.6) still gets the pill's floor.
        val short = citationChipWidth("x")
        val long = citationChipWidth("a-very-long-domain-name-for-a-source.example.com")
        assertEquals(56f, short.value, 0.01f)
        // "x.io" (26.4 + 34) is already past the floor and keeps its own width.
        assertEquals(60.4f, citationChipWidth("x.io").value, 0.01f)
        assertEquals(184f, long.value, 0.01f)
        // "example.com": 11 letters, the padding and the 12sp icon with its gap.
        assertEquals(11 * 6.6f + 18f + 16f, citationChipWidth("example.com").value, 0.01f)
    }
}
