package me.rerere.locallm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A ceiling that refuses the load is kept as such; one an older build stored at the smallest size
 * never starts refusing after the update, since no kill was judged under the new rule.
 */
class ContextCapTest {

    private val Cap = LocalRuntimePreferences.ContextCap

    @Test
    fun `a refusing ceiling keeps its mark and its cause through the store`() {
        val refusing = LocalRuntimePreferences.ContextCap(4096, 4096, 1_000, LocalRuntimePreferences.ContextCap.Cause.CRASH, refusesLoad = true)
        assertEquals(refusing, Cap.decode(Cap.encode(refusing)))

        val noCause = refusing.copy(cause = null)
        assertEquals(noCause, Cap.decode(Cap.encode(noCause)))

        val capping = LocalRuntimePreferences.ContextCap(8192, 16384, 1_000, LocalRuntimePreferences.ContextCap.Cause.MEMORY)
        assertEquals("a plain ceiling is stored as before", "8192|16384|1000|memory", Cap.encode(capping))
        assertEquals(capping, Cap.decode(Cap.encode(capping)))
    }

    @Test
    fun `a smallest-size ceiling an older build stored does not refuse`() {
        assertFalse(Cap.decode("4096|4096|1000|memory")!!.refusesLoad)
        assertFalse(Cap.decode("4096|4096|1000")!!.refusesLoad)
        assertTrue(Cap.decode("4096|4096|1000|memory|refuses")!!.refusesLoad)
    }
}
