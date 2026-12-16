package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B4 (G12): a streaming paragraph is rebuilt on every reveal step, and each rebuild used to
 * typeset every formula in it again. A formula is now typeset once for the whole app.
 */
class LatexCacheTest {

    private val black = 0xFF000000.toInt()

    private fun key(latex: String, fontPx: Float = 42f, color: Int = black) =
        LatexKey(latex, fontPx, color, maxWidthPx = fontPx * 2)

    /** The closed `$...$` formulas in a paragraph streamed up to here. */
    private fun formulasIn(text: String): List<String> {
        val parts = text.split('$')
        return parts.indices.filter { it % 2 == 1 && it < parts.lastIndex }.map { "$" + parts[it] + "$" }
    }

    @Test
    fun `ten reveal steps of a paragraph with three formulas typeset each formula once`() {
        var typesets = 0
        val cache = LatexCache<String>(maxEntries = 64) { typesets++; "drawn ${it.latex}" }
        val paragraph = "The area is \$\\pi r^2\$, the sum \$\\sum_i x_i\$ and the turn \$e^{i\\pi}\$ - all of them, written out in full."
        val steps = (1..10).map { step -> paragraph.substring(0, paragraph.length * step / 10) }

        for (shown in steps) formulasIn(shown).forEach { cache.get(key(it)) }

        assertEquals(3, formulasIn(paragraph).size)
        assertEquals(3, typesets)
    }

    @Test
    fun `a formula at another size or colour is typeset on its own`() {
        var typesets = 0
        val cache = LatexCache<String>(maxEntries = 64) { typesets++; it.latex }
        cache.get(key("x^2"))
        cache.get(key("x^2", fontPx = 48f))
        cache.get(key("x^2", color = 0xFFFFFFFF.toInt()))
        cache.get(key("x^2"))
        assertEquals(3, typesets)
    }

    @Test
    fun `past its bound the least recently used formula is dropped`() {
        var typesets = 0
        val cache = LatexCache<String>(maxEntries = 2) { typesets++; it.latex }
        cache.get(key("a"))
        cache.get(key("b"))
        cache.get(key("a")) // "a" is now the most recently used
        cache.get(key("c")) // drops "b"
        assertEquals(2, cache.size)
        assertNull(cache.peek(key("b")))
        cache.get(key("a"))
        assertEquals(3, typesets)
        cache.get(key("b"))
        assertEquals(4, typesets)
    }

    @Test
    fun `a display formula in history is not typeset on the main thread`() {
        // Outside a stream it used to be typeset in composition, on the frame it scrolled in.
        val formula = LatexKey("\\int_0^1 x^{${System.nanoTime()}} dx", 42f, black, background = 0)
        assertNull("typeset off the main thread, its source shows meanwhile", initialLatex(formula))
        assertNull("nothing was typeset", displayLatexCache.peek(formula))
    }

    @Test
    fun `warming a reply never pushes out what it typesets itself, nor most of what the chat has`() {
        // A reply with more formulas than the cache holds used to evict its own first formulas
        // (and every formula on screen) before they were drawn.
        var typesets = 0
        val cache = LatexCache<String>(maxEntries = 8) { typesets++; it.latex }
        val onScreen = key("on screen")
        cache.get(onScreen)
        val reply = (1..20).map { key("f$it") }
        warmInto(cache, reply)
        assertEquals(1 + 4, typesets)
        assertEquals("on screen", cache.peek(onScreen)?.value)
        reply.take(4).forEach { assertEquals(it.latex, cache.peek(it)?.value) }
        // What is cached already costs nothing.
        warmInto(cache, reply.take(4))
        assertEquals(5, typesets)
    }

    @Test
    fun `the style on screen is warmed first`() {
        // LatexStyles lists the oldest style first; the budget used to go to it.
        val keys = newestStyleFirst(listOf(30f to 1, 42f to 2), listOf("a", "b")) { (fontPx, color), formula -> key(formula, fontPx, color) }
        assertEquals(listOf(42f, 42f, 30f, 30f), keys.map { it.fontPx })
    }

    @Test
    fun `a formula that cannot be typeset is not tried again`() {
        var typesets = 0
        val cache = LatexCache<String?>(maxEntries = 8) { typesets++; null }
        assertNull(cache.get(key("\\broken{")))
        assertNull(cache.get(key("\\broken{")))
        assertEquals(1, typesets)
        assertNull(cache.peek(key("\\broken{"))?.value)
    }
}
