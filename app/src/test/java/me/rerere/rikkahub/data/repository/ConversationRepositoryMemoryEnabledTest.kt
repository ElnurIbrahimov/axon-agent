package me.rerere.rikkahub.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Phase A full-protocol round - [ConversationEntity.memoryEnabled] storage codec. The
 * per-conversation memory toggle is persisted through [encodeMemoryEnabled]; a regression
 * here silently breaks the inherit/pin/unpin semantics (empty string means "inherit the
 * assistant flag", "1"/"0" pin it for the conversation only). Exercised directly, like
 * [ConversationRepositoryChatModelIdTest]: the full repository needs Robolectric or a
 * mocking library, neither of which this module has.
 */
class ConversationRepositoryMemoryEnabledTest {

    @Test
    fun `inherit round-trips as an empty column`() {
        assertEquals("", encodeMemoryEnabled(null))
        assertNull(decodeMemoryEnabled(""))
    }

    @Test
    fun `pinned values round-trip`() {
        assertEquals("1", encodeMemoryEnabled(true))
        assertEquals(true, decodeMemoryEnabled("1"))
        assertEquals("0", encodeMemoryEnabled(false))
        assertEquals(false, decodeMemoryEnabled("0"))
    }

    @Test
    fun `an unknown stored value decodes as inherit instead of throwing`() {
        assertNull(decodeMemoryEnabled("garbage"))
    }
}
