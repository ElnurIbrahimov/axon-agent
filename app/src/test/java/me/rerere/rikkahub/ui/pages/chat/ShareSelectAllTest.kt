package me.rerere.rikkahub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

/** Share starts with the tapped message; "Select all" then takes every message, not none. */
class ShareSelectAllTest {

    private val all = List(4) { Uuid.random() }

    @Test
    fun `select all after share selects every message`() {
        assertEquals(all, selectAllResult(shareSelection(all[2]), all))
    }

    @Test
    fun `select all from nothing selects every message`() {
        assertEquals(all, selectAllResult(emptyList(), all))
    }

    @Test
    fun `select all when everything is selected clears`() {
        assertEquals(emptyList<Uuid>(), selectAllResult(all.reversed(), all))
    }

    @Test
    fun `an empty chat stays empty`() {
        assertEquals(emptyList<Uuid>(), selectAllResult(emptyList(), emptyList()))
    }
}
