package me.rerere.ai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** dig 06 F-04 - the UI read API of the failure registry. */
class FailedKeyStoreStatusTest {

    @Test
    fun `parkedUntil reports only parked keys`() {
        FailedKeyStore.mark("f04-p1", "key-a", System.currentTimeMillis() + 60_000)
        val out = FailedKeyStore.parkedUntil("f04-p1", listOf("key-a", "key-b"))
        assertTrue("parked key reports a future recovery", out["key-a"]!! > System.currentTimeMillis())
        assertEquals(0L, out["key-b"]!!)
    }

    @Test
    fun `parkedUntil treats expired marks as selectable`() {
        FailedKeyStore.mark("f04-p2", "k", System.currentTimeMillis() - 1)
        assertEquals(0L, FailedKeyStore.parkedUntil("f04-p2", listOf("k"))["k"]!!)
    }

    @Test
    fun `splitApiKeys handles whitespace, commas and duplicates`() {
        assertEquals(listOf("a", "b", "c"), splitApiKeys(" a, b\nc\n a "))
        assertEquals(emptyList<String>(), splitApiKeys("   "))
    }
}
