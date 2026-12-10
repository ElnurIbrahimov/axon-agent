package me.rerere.llamacpp

import me.rerere.locallm.ArmedWork
import me.rerere.locallm.LocalRuntimePreferences
import me.rerere.locallm.ProcessExit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the launch sweep does with a llama.cpp load marker an earlier process left. Before, a
 * model Android killed for memory while it loaded was planned at the same size on the next try
 * and killed again: nothing recorded the kill.
 */
class LlamaCppLoadGuardTest {

    private val pid = 31337
    private fun marker(nCtx: Int = 32768) =
        LoadMarker(fileName = "gemma-4-E2B_q4_0-it.gguf", nCtx = nCtx, work = ArmedWork(armedAtMs = 1_000, pid = pid))

    private fun exit(kind: ProcessExit.Kind, at: Long = 2_000, exitPid: Int = pid) =
        ProcessExit(timestampMs = at, pid = exitPid, kind = kind)

    @Test
    fun `a low-memory kill during the load caps the model one rung lower`() {
        assertEquals(
            LocalRuntimePreferences.ContextCap(
                maxContext = 16384,
                failedContext = 32768,
                atMs = 2_000,
                cause = LocalRuntimePreferences.ContextCap.Cause.MEMORY,
            ),
            LlamaCppLoadGuard.capAfter(marker(), listOf(exit(ProcessExit.Kind.LOW_MEMORY)), bootAtMs = 0L),
        )
    }

    @Test
    fun `a memory kill reported as signal 9 caps it too`() {
        val cap = LlamaCppLoadGuard.capAfter(marker(), listOf(exit(ProcessExit.Kind.SIGKILL)), bootAtMs = 0L)
        assertEquals(16384, cap?.maxContext)
        assertEquals("a signal 9 is Android taking memory back", LocalRuntimePreferences.ContextCap.Cause.MEMORY, cap?.cause)
    }

    @Test
    fun `a cap says whether the load crashed or ran out of memory`() {
        assertEquals(
            LocalRuntimePreferences.ContextCap.Cause.CRASH,
            LlamaCppLoadGuard.capAfter(marker(), listOf(exit(ProcessExit.Kind.NATIVE_CRASH)), bootAtMs = 0L)?.cause,
        )
        assertEquals(
            LocalRuntimePreferences.ContextCap.Cause.MEMORY,
            LlamaCppLoadGuard.capAfter(marker(), listOf(exit(ProcessExit.Kind.LOW_MEMORY)), bootAtMs = 0L)?.cause,
        )
    }

    @Test
    fun `a deleted model's marker is the one that goes, and only that one`() {
        val stored = marker().encode()
        assertTrue(LlamaCppLoadGuard.namesFile(stored, "gemma-4-E2B_q4_0-it.gguf"))
        assertFalse("another model's marker stays", LlamaCppLoadGuard.namesFile(stored, "LFM3-1.7B-QAD-Q4_0.gguf"))
        assertFalse("no marker", LlamaCppLoadGuard.namesFile(null, "gemma-4-E2B_q4_0-it.gguf"))
        val odd = marker().copy(fileName = "weird|name.gguf").encode()
        assertTrue("a name with the separator in it", LlamaCppLoadGuard.namesFile(odd, "weird|name.gguf"))
        assertFalse(LlamaCppLoadGuard.namesFile(odd, "name.gguf"))
    }

    @Test
    fun `a cap lapses a week after the kill`() {
        val cap = LocalRuntimePreferences.ContextCap(maxContext = 16384, failedContext = 32768, atMs = 2_000)
        assertTrue(cap.isLive(nowMs = 2_000 + LocalRuntimePreferences.ContextCap.TTL_MS - 1))
        assertFalse(cap.isLive(nowMs = 2_000 + LocalRuntimePreferences.ContextCap.TTL_MS))
    }

    @Test
    fun `a native crash during the load also caps it`() {
        assertEquals(8192, LlamaCppLoadGuard.capAfter(marker(nCtx = 16384), listOf(exit(ProcessExit.Kind.NATIVE_CRASH)), bootAtMs = 0L)?.maxContext)
    }

    @Test
    fun `any other end, or no record, caps nothing`() {
        assertNull(LlamaCppLoadGuard.capAfter(marker(), listOf(exit(ProcessExit.Kind.OTHER)), bootAtMs = 0L))
        assertNull(LlamaCppLoadGuard.capAfter(marker(), emptyList(), bootAtMs = 0L))
        assertNull("another process's kill", LlamaCppLoadGuard.capAfter(marker(), listOf(exit(ProcessExit.Kind.LOW_MEMORY, exitPid = 7)), bootAtMs = 0L))
        assertNull("a kill before the load began", LlamaCppLoadGuard.capAfter(marker(), listOf(exit(ProcessExit.Kind.LOW_MEMORY, at = 500)), bootAtMs = 0L))
    }

    @Test
    fun `a marker without a planned size caps nothing`() {
        assertNull(LlamaCppLoadGuard.capAfter(marker(nCtx = 0), listOf(exit(ProcessExit.Kind.LOW_MEMORY)), bootAtMs = 0L))
    }

    @Test
    fun `the cap feeds the planner and the next load is one size smaller`() {
        val cap = LlamaCppLoadGuard.capAfter(marker(nCtx = 16384), listOf(exit(ProcessExit.Kind.LOW_MEMORY)), bootAtMs = 0L)
        val plan = ContextPlanner.plan(FakeModel()::measure, 12_000_000_000L, emptyList(), 500, maxContext = cap?.maxContext)
        assertEquals(8192, plan?.nCtx)
    }

    @Test
    fun `a marker survives its stored form, file names with separators included`() {
        val odd = marker().copy(fileName = "weird|name.gguf")
        assertEquals(odd, LoadMarker.decode(odd.encode()))
        assertNull(LoadMarker.decode(null))
        assertNull(LoadMarker.decode("1|2|x"))
    }
}
