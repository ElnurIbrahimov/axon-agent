package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.testsupport.HostBash
import me.rerere.rikkahub.testsupport.WslBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Collections

/**
 * A foreground command still going at its timeout carries on as a job and says when it ends, on
 * either path; on the bridge its output shows while it runs and what it printed so far reaches the
 * model.
 */
class TermuxLongRunTest {

    @Test
    fun `a kept run signals its end only when the capture gave up on it`() {
        assumeTrue("needs a bash", HostBash.path != null)
        val base = HostBash.tempDir()
        fun script(id: String) = TermuxRuns.keptWrapperScript(id, "MARK", 4_000, 1_000, base, onDetachedEnd = "echo done:\$ec > '$base/$id.sig'")

        HostBash.run(script("ex_a"), "bash", "-c", "exit 2")
        assertFalse("a run the capture saw end says nothing", File(base, "ex_a.sig").exists())

        val marker = Thread {
            repeat(50) {
                if (File(base, "ex_b").isDirectory) {
                    File(base, "ex_b/detached").writeText("")
                    return@Thread
                }
                Thread.sleep(20)
            }
        }.apply { start() }
        HostBash.run(script("ex_b"), "bash", "-c", "sleep 1; exit 3")
        marker.join()
        assertEquals("done:3", File(base, "ex_b.sig").readText(Charsets.UTF_8).trim())
    }

    @Test
    fun `the timeout note points at the kept output and carries what was printed`() {
        val p = termuxRunPayload(
            CaptureResult.Timeout, "ex_9", tracked = true, background = false,
            timeoutMs = 60_000, durationMs = 60_000, maxOut = 8_000, maxErr = 2_000,
            outputSoFar = "step 1 ok\nstep 2 ...",
        )
        assertEquals("step 1 ok\nstep 2 ...", p["output_so_far"]?.jsonPrimitive?.content)
        val note = p["note"]?.jsonPrimitive?.content.orEmpty()
        assertTrue(note, note.contains("exec_job_read") && note.contains("notification"))
    }

    @Test
    fun `on the bridge output arrives while it runs and a left-running job signals its end`() = runBlocking(Dispatchers.IO) {
        val helper = WslBridge.start()
        val client = helper?.connect()
        assumeTrue("needs WSL to run the helper", client != null)
        try {
            val seen = Collections.synchronizedList(mutableListOf<String>())
            val r = withTimeout(30_000) {
                TermuxBridge.runOn(
                    client!!, "/bin/sh", arrayOf("-c", "echo first; sleep 1.5; echo second"), "", 700, "r_l1",
                    killOnTimeout = false, keep = 4_000 to 1_000, shell = "/bin/bash",
                    onDetachedEnd = "echo fired:\$ec > \$HOME/r_l1.sig",
                    onOutput = { seen += it },
                ) { error("no fallback expected") }
            }
            assertEquals(CaptureResult.Timeout, r)
            assertTrue("output showed before the end: $seen", seen.any { it.contains("first") })
            Thread.sleep(2_000)
            val sig = withTimeout(20_000) {
                TermuxBridge.runOn(
                    client!!, "/bin/sh", arrayOf("-c", "cat \$HOME/r_l1.sig"), "", 10_000, "r_l2",
                    killOnTimeout = true, keep = null, shell = "/bin/bash",
                ) { error("no fallback expected") }
            } as CaptureResult.Success
            assertEquals("fired:0", sig.stdout.trim())
        } finally {
            client?.close()
            helper?.close()
        }
    }
}
