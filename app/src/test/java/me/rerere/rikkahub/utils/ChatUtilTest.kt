package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatUtilTest {
    @Test
    fun `allows agc camera configs as text documents`() {
        assertTrue(isAllowedFileType("camera-config.agc", "application/octet-stream"))
        assertTrue(isAllowedFileType("CAMERA-CONFIG.AGC", "application/octet-stream"))
    }

    @Test
    fun `still rejects unknown binary file types`() {
        assertFalse(isAllowedFileType("archive.unknown", "application/octet-stream"))
    }

    @Test
    fun `route text survives the trip with any characters`() {
        val samples = listOf(
            "@Rex ",
            "About this: x. How it went: ",
            "“Which is true?”",
            "Mən bilirəm",
            "Привет",
            "😀 hi",
        )
        for (text in samples) {
            assertEquals(text, decodeRouteText(encodeRouteText(text)))
        }
        assertNull(encodeRouteText(null))
        assertNull(encodeRouteText(""))
        assertNull(decodeRouteText(null))
    }

    @Test
    fun `text that is not base64 opens as written`() {
        assertEquals("@Rex ", decodeRouteText("@Rex "))
        assertEquals("About this: x. How it went: ", decodeRouteText("About this: x. How it went: "))
    }
}
