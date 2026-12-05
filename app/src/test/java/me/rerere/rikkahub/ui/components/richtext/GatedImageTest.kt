package me.rerere.rikkahub.ui.components.richtext

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Remote reply images wait for a tap; local, content and data images load at once. */
class GatedImageTest {

    @Test
    fun `web addresses are remote and wait for a tap`() {
        assertTrue(isRemoteImageUrl("https://evil.example/p.png?d=secret"))
        assertTrue(isRemoteImageUrl("HTTP://evil.example/p.png"))
        assertTrue(isRemoteImageUrl("//cdn.example/p.png"))
    }

    @Test
    fun `local, content and data images load at once`() {
        assertFalse(isRemoteImageUrl("file:///data/user/0/excp/files/images/a.png"))
        assertFalse(isRemoteImageUrl("content://media/external/images/1"))
        assertFalse(isRemoteImageUrl("data:image/png;base64,AAAA"))
        assertFalse(isRemoteImageUrl("/storage/emulated/0/Pictures/a.png"))
    }

    @Test
    fun `the chip names the host, not the whole address`() {
        assertEquals("evil.example", remoteImageHost("https://evil.example/p.png?d=secret"))
        assertEquals("cdn.example", remoteImageHost("//cdn.example/p.png"))
        assertEquals("host.example", remoteImageHost("https://user:pw@host.example/x"))
    }
}
