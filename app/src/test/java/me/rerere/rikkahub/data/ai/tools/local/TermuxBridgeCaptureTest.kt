package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.testsupport.WslBridge
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * A Termux call made through the bridge: what the tools get back, and what happens to the command
 * at a timeout, a Stop, and for an incognito run. Runs the real helper in WSL.
 */
class TermuxBridgeCaptureTest {

    private var helper: WslBridge.Running? = null
    private var client: TermuxBridgeClient? = null

    @Before
    fun up() {
        helper = WslBridge.start()
        client = helper?.connect()
        assumeTrue("needs WSL to run the helper", client != null)
    }

    @After
    fun down() {
        client?.close()
        helper?.close()
    }

    private suspend fun run(
        script: String,
        runId: String,
        keep: Pair<Int, Int>? = 4_000 to 1_000,
        timeoutMs: Long = 15_000,
        killOnTimeout: Boolean = true,
    ): CaptureResult = withTimeout(30_000) {
        TermuxBridge.runOn(
            client!!, "/bin/sh", arrayOf("-c", script), "", timeoutMs, runId, killOnTimeout, keep,
            shell = "/bin/bash",
        ) { error("the bridge was up; no fallback kill expected") }!!
    }

    private suspend fun sh(script: String) = (run(script, "r_q" + System.nanoTime(), keep = null) as CaptureResult.Success).stdout.trim()

    @Test
    fun `output, exit code and full sizes come back`() = runBlocking(Dispatchers.IO) {
        val r = run("echo hi; echo bad >&2; exit 4", "r_c1") as CaptureResult.Success
        assertEquals("hi\n", r.stdout)
        assertEquals("bad\n", r.stderr)
        assertEquals(4, r.exitCode)
        assertEquals(3L, r.fullStdoutBytes)
    }

    @Test
    fun `long output keeps its start and end, the rest stays in the run folder`() = runBlocking(Dispatchers.IO) {
        val r = run("seq 1 40000", "r_c2") as CaptureResult.Success
        assertTrue(r.stdout.startsWith("1\n2\n"))
        assertTrue(r.stdout.trimEnd().endsWith("\n40000"))
        assertTrue(r.stdout.contains("bytes omitted"))
        assertEquals(sh("wc -c < \$HOME/.axon/runs/r_c2/out").toLong(), r.fullStdoutBytes)
    }

    @Test
    fun `a timeout ends the whole group when asked to`() = runBlocking(Dispatchers.IO) {
        val r = run("sleep 30 & sleep 30", "r_c3", timeoutMs = 500, killOnTimeout = true)
        assertEquals(CaptureResult.Timeout, r)
        assertEquals("143", sh("cat \$HOME/.axon/runs/r_c3/exit"))
    }

    @Test
    fun `a timeout leaves a user's command running as a job`() = runBlocking(Dispatchers.IO) {
        val r = run("sleep 1; echo late", "r_c4", timeoutMs = 300, killOnTimeout = false)
        assertEquals(CaptureResult.Timeout, r)
        Thread.sleep(2_000)
        assertEquals("late", sh("cat \$HOME/.axon/runs/r_c4/out"))
        assertEquals("0", sh("cat \$HOME/.axon/runs/r_c4/exit"))
    }

    @Test
    fun `an incognito or internal run leaves no folder`() = runBlocking(Dispatchers.IO) {
        val r = run("echo secret", "r_c5", keep = null) as CaptureResult.Success
        assertEquals("secret\n", r.stdout)
        assertEquals(null, r.fullStdoutBytes)
        assertEquals("gone", sh("[ -d \$HOME/.axon/runs/r_c5 ] && echo kept || echo gone"))
    }

    @Test
    fun `a stopped call stops its command`() = runBlocking(Dispatchers.IO) {
        val job = launch { run("sleep 30", "r_c6", timeoutMs = 60_000) }
        Thread.sleep(800)
        job.cancel()
        job.join()
        assertEquals("143", sh("cat \$HOME/.axon/runs/r_c6/exit"))
    }
}

/** The start-and-end buffer the bridge path fills, without a helper. */
class HeadTailTest {
    @Test
    fun `under budget everything is kept`() {
        val h = HeadTail(100)
        h.add("hello ".toByteArray())
        h.add("world".toByteArray())
        assertEquals("hello world", h.text())
        assertEquals(11L, h.total)
    }

    @Test
    fun `over budget the start and end stay with the gap named`() {
        val h = HeadTail(40)
        repeat(100) { h.add("line $it\n".toByteArray()) }
        val t = h.text()
        assertTrue(t.startsWith("line 0\n"))
        assertTrue(t.endsWith("line 99\n"))
        assertTrue(t.contains("bytes omitted"))
        assertEquals((0 until 100).sumOf { "line $it\n".length }.toLong(), h.total)
    }

    @Test
    fun `a character cut at the edge is dropped, not shown broken`() {
        val h = HeadTail(40)
        repeat(50) { h.add("€".toByteArray()) }
        assertFalse(h.text().contains('�'))
    }
}
