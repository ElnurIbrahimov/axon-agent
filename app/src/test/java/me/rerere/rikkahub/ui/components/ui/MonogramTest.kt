package me.rerere.rikkahub.ui.components.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Premium batch 2 - a person's monogram: the same name always wears the same one of the eight
 * warm tints (on every screen, after every restart), and the initial is the name's first letter.
 */
class MonogramTest {

    @Test
    fun `a name keeps its tint, whatever its case or spaces`() {
        // Pinned values: a change here would recolour every face he already knows.
        assertEquals(4, monogramTint("Ilqar"))
        assertEquals(4, monogramTint("Sam"))
        assertEquals(5, monogramTint("Kamran"))
        assertEquals(0, monogramTint("Kirill"))
        assertEquals(4, monogramTint("Gülnar"))
        assertEquals(monogramTint("Ilqar"), monogramTint("  ilqar "))
        assertEquals(monogramTint("Ilqar"), monogramTint("ILQAR"))
        assertEquals("the same call twice gives the same tint", monogramTint("Şəbnəm"), monogramTint("Şəbnəm"))
    }

    @Test
    fun `every tint index is one of the eight, and names spread across them`() {
        val names = (1..200).map { "person $it" } + listOf("", " ", "?", "😀", "İlqar", "x".repeat(500))
        val tints = names.map { monogramTint(it) }
        assertTrue(tints.all { it in 0 until MONOGRAM_TINTS })
        assertEquals("200 names use all eight tints", MONOGRAM_TINTS, tints.toSet().size)
    }

    @Test
    fun `the initial is the first letter or digit, upper-cased`() {
        assertEquals("I", monogramInitial("ilqar"))
        assertEquals("Ş", monogramInitial("şəbnəm"))
        assertEquals("I", monogramInitial("@ilqar"))
        assertEquals("K", monogramInitial("  \"Kamran (2)\""))
        assertEquals("4", monogramInitial("42 Wallaby Way"))
        assertEquals("?", monogramInitial(""))
        assertEquals("?", monogramInitial("😀 !"))
        // A letter outside the BMP stays whole, not half a surrogate pair.
        assertEquals("𐐀", monogramInitial("𐐨bc"))
    }
}
