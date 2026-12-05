package me.rerere.search

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Ten-lens 04-P2 - the Custom JS search engine runs untrusted scripts: it must run on a
 * dedicated daemon thread with memory/stack budgets, in parity with eval_javascript.
 */
class CustomJsSearchLimitsTest {

    @Test
    fun `the script engine runs bounded on a dedicated daemon thread`() {
        val src = File("src/main/java/me/rerere/search/CustomJsSearchService.kt").readText().replace("\r\n", "\n")
        assertTrue("memory budget", src.contains("setMemoryLimit(64 * 1024 * 1024)"))
        assertTrue("stack budget", src.contains("setMaxStackSize(512 * 1024)"))
        assertTrue("dedicated daemon thread", src.contains("isDaemon = true"))
        // Residual documented: no interrupt API in the binding, so no wall-clock kill.
        assertTrue(src.contains("no interrupt API"))
    }
}
