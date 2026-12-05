package me.rerere.rikkahub.data.datastore

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Automatic memory saving is on by default. An existing install had "off" stored by every
 * settings save without anyone choosing it; that reads as on until a choice is stored under the
 * new rule, and an owner who then turns it off keeps it off.
 */
class MemoryExtractionDefaultTest {

    @Test
    fun `a fresh install saves memories automatically`() {
        assertTrue(memoryExtractionFrom(stored = null, choiceKept = false))
        assertTrue(Settings().memoryExtractionEnabled)
    }

    @Test
    fun `an off written by the old default reads as on`() {
        assertTrue(memoryExtractionFrom(stored = false, choiceKept = false))
    }

    @Test
    fun `an off chosen after the change stays off`() {
        assertFalse(memoryExtractionFrom(stored = false, choiceKept = true))
        assertTrue(memoryExtractionFrom(stored = true, choiceKept = true))
    }
}
