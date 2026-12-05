package me.rerere.rikkahub.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA round - pins the per-conversation memory override resolution used by ChatService.
 */
class MemoryOverrideTest {

    @Test
    fun `null override inherits the assistant flag`() {
        assertTrue(resolveMemoryEnabled(overridden = null, assistantEnabled = true))
        assertFalse(resolveMemoryEnabled(overridden = null, assistantEnabled = false))
    }

    @Test
    fun `override wins in both directions`() {
        assertTrue(resolveMemoryEnabled(overridden = true, assistantEnabled = false))
        assertFalse(resolveMemoryEnabled(overridden = false, assistantEnabled = true))
    }

    @Test
    fun `matching override is a no-op`() {
        assertTrue(resolveMemoryEnabled(overridden = true, assistantEnabled = true))
        assertFalse(resolveMemoryEnabled(overridden = false, assistantEnabled = false))
    }
}
