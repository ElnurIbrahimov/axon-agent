package me.rerere.rikkahub.data.ai.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Free-reading round - the reader UA resolver: user override wins, blank = browser-shaped. */
class ReaderAgentTest {

    @Test
    fun `blank network user-agent resolves to the browser-shaped default`() {
        assertEquals(ReaderAgent.DEFAULT, ReaderAgent.resolve(""))
        assertEquals(ReaderAgent.DEFAULT, ReaderAgent.resolve("   "))
    }

    @Test
    fun `a configured network user-agent wins and is trimmed`() {
        assertEquals("MyCustomAgent/1.0", ReaderAgent.resolve("  MyCustomAgent/1.0 "))
    }

    @Test
    fun `the default is browser-shaped`() {
        assertTrue(ReaderAgent.DEFAULT.contains("Mozilla/5.0"))
        assertTrue(ReaderAgent.DEFAULT.contains("Chrome/"))
    }
}
