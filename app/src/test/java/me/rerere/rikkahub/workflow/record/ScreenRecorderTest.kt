package me.rerere.rikkahub.workflow.record

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** SOTA plan 5.3 - recorder filters: denylist, dedup, caps, auto-stop. Pure. */
class ScreenRecorderTest {

    @After
    fun tearDown() {
        ScreenRecorder.stop()
    }

    private fun click(value: String, atMs: Long) = ScreenRecorder.RecordedEvent(
        kind = ScreenRecorder.KIND_CLICK, packageName = "com.example.app", by = "text", value = value, atMs = atMs,
    )

    @Test
    fun `sensitive packages and our own app never record`() {
        assertTrue(ScreenRecorder.isDenylistedPackage("com.bitwarden.mobile"))
        assertTrue(ScreenRecorder.isDenylistedPackage("com.1password.android"))
        assertTrue(ScreenRecorder.isDenylistedPackage(me.rerere.rikkahub.BuildConfig.APPLICATION_ID))
        assertFalse(ScreenRecorder.isDenylistedPackage("com.example.notes"))
    }

    @Test
    fun `consecutive duplicates inside the window are dropped`() {
        val existing = listOf(click("Send", atMs = 1000))
        assertFalse(ScreenRecorder.shouldAccept(existing, click("Send", atMs = 1500), nowMs = 1500))
        assertTrue(ScreenRecorder.shouldAccept(existing, click("Send", atMs = 4000), nowMs = 4000))
        assertTrue(ScreenRecorder.shouldAccept(existing, click("Cancel", atMs = 1500), nowMs = 1500))
    }

    @Test
    fun `typing into one field keeps only its final value`() {
        ScreenRecorder.start()
        fun typed(text: String) = ScreenRecorder.RecordedEvent(
            kind = ScreenRecorder.KIND_TEXT, packageName = "com.example.app", by = "text", value = "Search", text = text,
        )
        ScreenRecorder.note(typed("s"), nowMs = 1_000)
        ScreenRecorder.note(typed("sa"), nowMs = 1_100)
        ScreenRecorder.note(typed("salam"), nowMs = 1_400)
        assertEquals(listOf("salam"), ScreenRecorder.events.value.map { it.text })
    }

    @Test
    fun `a field without a view id is found by its hint, a row by its first line`() {
        assertEquals("view_id_resource_name" to "app:id/q", ScreenRecorder.fieldSelector("app:id/q", "Search", null))
        assertEquals("text" to "Search", ScreenRecorder.fieldSelector(null, "Search", null))
        assertEquals("content_description" to "Message", ScreenRecorder.fieldSelector("", null, "Message"))
        assertEquals(null, ScreenRecorder.fieldSelector(null, " ", null))
        assertEquals("Wi-Fi", ScreenRecorder.firstLine(listOf(null, " ", "Wi-Fi", "Connected")))
    }

    @Test
    fun `payload-less events are rejected`() {
        val blank = ScreenRecorder.RecordedEvent(kind = ScreenRecorder.KIND_CLICK, packageName = "com.example.app")
        assertFalse(ScreenRecorder.shouldAccept(emptyList(), blank, nowMs = 0))
    }

    @Test
    fun `event cap auto-stops the session`() {
        ScreenRecorder.start()
        for (i in 0 until ScreenRecorder.MAX_EVENTS) {
            ScreenRecorder.note(
                ScreenRecorder.RecordedEvent(
                    kind = ScreenRecorder.KIND_CLICK, packageName = "com.example.app", by = "text", value = "v$i",
                ),
                nowMs = 1000L + i * 3000L,
            )
        }
        assertEquals(ScreenRecorder.MAX_EVENTS, ScreenRecorder.events.value.size)
        // One more accepted note hits the cap and stops the session.
        ScreenRecorder.note(
            ScreenRecorder.RecordedEvent(
                kind = ScreenRecorder.KIND_CLICK, packageName = "com.example.app", by = "text", value = "tail",
            ),
            nowMs = 1_000_000L,
        )
        assertFalse(ScreenRecorder.recording.value)
    }
}
