package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ChatService registers a process-lifecycle observer, which Android allows only on the main
 * thread. Built off main (a receiver, a worker, a boot sweep resolving it first), the
 * constructor used to throw; the registration is now posted to main instead.
 */
class MainThreadRegistrationTest {

    @Test
    fun `on main the observer registers at once`() {
        val events = mutableListOf<String>()
        registerOnMain(isMain = true, register = { events += "registered" }, post = { events += "posted"; it() })
        assertEquals(listOf("registered"), events)
    }

    @Test
    fun `off main the registration is posted to main`() {
        val events = mutableListOf<String>()
        var posted: (() -> Unit)? = null
        registerOnMain(isMain = false, register = { events += "registered" }, post = { posted = it; events += "posted" })
        assertEquals(listOf("posted"), events)
        posted!!()
        assertEquals(listOf("posted", "registered"), events)
    }
}
