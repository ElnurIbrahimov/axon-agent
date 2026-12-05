package me.rerere.rikkahub.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Any installed app can start ExternalAutomationActivity. Reading one extra unparcels the whole
 * Bundle, and a Bundle carrying a class this app does not have throws - on the main thread, before
 * the enabled/trust check, so it crashed the process even with the feature off.
 */
class ExternalAutomationExtrasTest {

    @Test
    fun `an extra that cannot be unparcelled is refused, not thrown`() {
        val read = readExtrasSafely<String> { throw RuntimeException("Parcelable encountered ClassNotFoundException") }
        assertNull(read)
    }

    @Test
    fun `readable extras come through`() {
        assertEquals("req-1", readExtrasSafely { "req-1" })
    }
}
