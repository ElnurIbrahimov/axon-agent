package me.rerere.rikkahub.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Security round pins: the web server can never start unauthenticated. Provisioning
 * generates a password when blank and forces the gate on, while a configured state stays
 * untouched.
 */
class WebAuthProvisioningTest {

    @Test
    fun `blank password and disabled gate provision both`() {
        val p = provisionWebAuth(jwtEnabled = false, password = "", generate = { "GEN" })
        assertTrue(p.changed)
        assertTrue(p.jwtEnabled)
        assertEquals("GEN", p.password)
    }

    @Test
    fun `blank password with the gate on provisions the password and keeps the gate`() {
        val p = provisionWebAuth(jwtEnabled = true, password = "  ", generate = { "GEN" })
        assertTrue(p.changed)
        assertTrue(p.jwtEnabled)
        assertEquals("GEN", p.password)
    }

    @Test
    fun `an existing password with the gate off turns the gate on`() {
        val p = provisionWebAuth(jwtEnabled = false, password = "hunter2", generate = { "GEN" })
        assertTrue(p.changed)
        assertTrue(p.jwtEnabled)
        assertEquals("hunter2", p.password)
    }

    @Test
    fun `a configured state is untouched`() {
        val p = provisionWebAuth(jwtEnabled = true, password = "hunter2", generate = { "GEN" })
        assertFalse(p.changed)
        assertTrue(p.jwtEnabled)
        assertEquals("hunter2", p.password)
    }

    @Test
    fun `generated passwords are url-safe, 24 chars, and distinct`() {
        val a = generateWebAuthPassword()
        val b = generateWebAuthPassword()
        assertEquals(24, a.length)
        assertEquals(24, b.length)
        assertTrue("two draws must differ", a != b)
        assertTrue(a.all { it.isLetterOrDigit() || it == '-' || it == '_' })
    }
}
