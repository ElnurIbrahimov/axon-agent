package me.rerere.rikkahub.ui.components.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/** The provider pills under the model search follow the list, the filtered list included. */
class ModelListPillTest {

    private val a = Uuid.parse("00000000-0000-0000-0000-00000000000a")
    private val b = Uuid.parse("00000000-0000-0000-0000-00000000000b")
    private val c = Uuid.parse("00000000-0000-0000-0000-00000000000c")
    private val providers = listOf(a, b, c)

    @Test
    fun `the pill is the provider whose models are at the top of the list`() {
        val positions = linkedMapOf(a to 0, b to 6, c to 12)

        assertEquals(0, pillIndexFor(3, positions, providers))
        assertEquals(1, pillIndexFor(7, positions, providers))
        assertEquals(2, pillIndexFor(20, positions, providers))
    }

    @Test
    fun `a search moves the headers and the pill follows the new positions`() {
        // While he searches, each provider shows fewer models: b's header moves up to 2.
        val filtered = linkedMapOf(a to 0, b to 2, c to 4)

        assertEquals(1, pillIndexFor(3, filtered, providers))
        assertEquals(2, pillIndexFor(5, filtered, providers))
    }

    @Test
    fun `the top of the list, or a row above every provider, goes back to the first pill`() {
        val positions = linkedMapOf(a to 3, b to 6)

        assertNull(pillIndexFor(0, positions, providers))
        assertNull("the favourites above the providers", pillIndexFor(2, positions, providers))
    }
}
