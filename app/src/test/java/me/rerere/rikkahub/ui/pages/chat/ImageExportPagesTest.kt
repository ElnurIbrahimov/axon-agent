package me.rerere.rikkahub.ui.pages.chat

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** A chat too tall for one image is split into several pages instead of being cut off. */
class ImageExportPagesTest {

    private fun pages(count: Int, fitsUpTo: Int): List<List<Int>> = runBlocking {
        val discarded = mutableListOf<List<Int>>()
        renderInPages(
            items = (1..count).toList(),
            render = { it },
            fits = { it.size <= fitsUpTo },
            discard = { discarded += it },
        )
    }

    @Test
    fun `a chat that fits is one page`() {
        assertEquals(listOf((1..4).toList()), pages(4, fitsUpTo = 10))
    }

    @Test
    fun `a chat that does not fit is split into pages in order with nothing lost`() {
        val result = pages(10, fitsUpTo = 3)
        assertEquals((1..10).toList(), result.flatten())
        assert(result.all { it.size <= 3 }) { result.toString() }
        assert(result.size > 1)
    }

    @Test
    fun `one message too tall on its own is still exported`() {
        assertEquals(listOf(listOf(1)), pages(1, fitsUpTo = 0))
    }

    @Test
    fun `a page is at most 4000 dp tall`() {
        // 4,000 dp at density 3 is 12,000 px: a 1620 x 12000 page, not a 30,000 px one.
        assertEquals(12_000, exportPageCapPx(androidx.compose.ui.unit.Density(3f)))
    }
}
