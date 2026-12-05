package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A table leaves the app in shapes other apps read: CSV that Excel opens right, HTML that pastes as cells. */
class TableExportTest {

    @Test
    fun `the csv starts with a byte order mark so excel reads non-latin text`() {
        val bytes = csvBytes("név,ad\nƏli,Bakı")
        assertEquals(listOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()), bytes.take(3))
        assertEquals("név,ad\nƏli,Bakı", String(bytes.drop(3).toByteArray(), Charsets.UTF_8))
    }

    @Test
    fun `the copied table carries an html table with escaped cells`() {
        val html = buildTableHtml(listOf("A", "B<c>"), listOf(listOf("1 & 2", "x")))
        assertTrue(html.startsWith("<table>"))
        assertTrue(html.contains("<th>B&lt;c&gt;</th>"))
        assertTrue(html.contains("<td>1 &amp; 2</td>"))
    }
}
