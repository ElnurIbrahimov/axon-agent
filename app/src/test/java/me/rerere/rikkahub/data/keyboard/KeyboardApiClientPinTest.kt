package me.rerere.rikkahub.data.keyboard

import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The binding callbacks run on the main thread, and the lock they take is held across a
 * handshake of up to 5 s. They used to wait for it with runBlocking, so a keyboard that died
 * mid-call could freeze the app for 5 s (ANR risk). They hand the locked work to a background
 * scope now.
 */
class KeyboardApiClientPinTest {

    private val source = SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/keyboard/KeyboardApiClient.kt")

    @Test
    fun `the binding callbacks never block the main thread`() {
        assertFalse(SourcePin.contains(source, "runBlocking"))
        assertTrue(SourcePin.contains(source, "scope.launch {"))
    }
}
