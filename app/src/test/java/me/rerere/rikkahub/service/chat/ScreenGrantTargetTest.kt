package me.rerere.rikkahub.service.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** "Always" on a screen-read tool granted the app on screen - which, at the tap, is this app. */
class ScreenGrantTargetTest {

    @Test
    fun `our own package is never the grant target`() {
        assertNull(screenGrantTarget("excp.rikkahub", "excp.rikkahub"))
        assertNull(screenGrantTarget(null, "excp.rikkahub"))
    }

    @Test
    fun `another app on screen is`() {
        assertEquals("com.whatsapp", screenGrantTarget("com.whatsapp", "excp.rikkahub"))
    }
}
