package me.rerere.locallm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * How the launch sweep judges a GPU crash marker an earlier process left. The old runtime read
 * any marker still on disk as a GPU crash, so a Stop during prompt reading, an engine error, a
 * low-memory kill or a swipe-away all pinned the model to the CPU until the next runtime update.
 */
class NativeExitSweepTest {

    private val sdk = "0.13.1"
    private val armedAt = 1_000L
    private val pid = 4242

    private fun marker(armed: ArmedWork? = ArmedWork(armedAt, pid), accelerator: String = "GPU") =
        GpuCrashMarker(
            key = "$sdk|$accelerator|gemma.litertlm",
            accelerator = accelerator,
            modelFile = "gemma.litertlm",
            armed = armed,
        )

    private fun exit(at: Long, kind: ProcessExit.Kind, exitPid: Int = pid, description: String? = null) =
        ProcessExit(timestampMs = at, pid = exitPid, kind = kind, description = description)

    private fun infer(
        markers: List<GpuCrashMarker>,
        exits: List<ProcessExit>,
        sinceMs: Long = 0L,
        lastUsed: String? = "GPU",
        bootAtMs: Long = 0L,
    ) = NativeExitSweep.inferGpuCrash(markers, exits, bootAtMs, sinceMs, lastUsed, sdk, "app@1")

    @Test
    fun `a native crash of the process that armed the marker is a GPU crash`() {
        val crash = infer(listOf(marker()), listOf(exit(2_000, ProcessExit.Kind.NATIVE_CRASH)))
        assertEquals(InferredGpuCrash(sdk, "app@1", 2_000, "GPU"), crash)
    }

    @Test
    fun `a memory kill, a user stop or any other exit only clears the marker`() {
        assertNull(infer(listOf(marker()), listOf(exit(2_000, ProcessExit.Kind.LOW_MEMORY))))
        assertNull(infer(listOf(marker()), listOf(exit(2_000, ProcessExit.Kind.SIGKILL))))
        // REASON_USER_REQUESTED, ANR, EXIT_SELF, a signal other than 9 and the rest map to OTHER.
        assertNull(infer(listOf(marker()), listOf(exit(2_000, ProcessExit.Kind.OTHER))))
    }

    @Test
    fun `a marker from before a reboot is not matched to a process after it`() {
        // Pids start over after a reboot: the crash at 9_000 is a later process with the same pid.
        val afterBoot = listOf(exit(9_000, ProcessExit.Kind.NATIVE_CRASH))
        assertNull(infer(listOf(marker()), afterBoot, bootAtMs = 5_000, lastUsed = "CPU"))
        // A crash from before the reboot is still that process's end.
        val beforeBoot = listOf(exit(2_000, ProcessExit.Kind.NATIVE_CRASH))
        assertEquals(2_000L, infer(listOf(marker()), beforeBoot, bootAtMs = 5_000)?.atMs)
    }

    @Test
    fun `no exit record only clears the marker`() {
        assertNull(infer(listOf(marker()), emptyList()))
    }

    @Test
    fun `a crash of another process or from before the arm time does not count`() {
        assertNull(infer(listOf(marker()), listOf(exit(2_000, ProcessExit.Kind.NATIVE_CRASH, exitPid = 99))))
        assertNull(infer(listOf(marker()), listOf(exit(500, ProcessExit.Kind.NATIVE_CRASH))))
    }

    @Test
    fun `the exit that ended the arming process is the first one after the arm time`() {
        // The same pid can be reused later; the process that armed the marker ended first.
        val exits = listOf(
            exit(2_000, ProcessExit.Kind.LOW_MEMORY),
            exit(9_000, ProcessExit.Kind.NATIVE_CRASH),
        )
        assertNull(infer(listOf(marker()), exits, lastUsed = "CPU"))
    }

    @Test
    fun `an old marker with no arm time cannot be judged and adds nothing`() {
        assertNull(infer(listOf(marker(armed = null)), listOf(exit(2_000, ProcessExit.Kind.NATIVE_CRASH)), lastUsed = "CPU"))
    }

    @Test
    fun `an unexplained LiteRT native crash counts once, and only after a GPU load`() {
        val litert = exit(3_000, ProcessExit.Kind.NATIVE_CRASH, exitPid = 7, description = "signal 11 in liblitertlm_jni.so")
        assertEquals(
            InferredGpuCrash(sdk, "app@1", 3_000, "GPU"),
            infer(emptyList(), listOf(litert), lastUsed = "GPU"),
        )
        assertNull("the last load ran on the CPU", infer(emptyList(), listOf(litert), lastUsed = "CPU"))
        assertNull("nothing loaded since the reset", infer(emptyList(), listOf(litert), lastUsed = null))
        assertNull("already handled by an earlier sweep", infer(emptyList(), listOf(litert), sinceMs = 3_000))
        val other = litert.copy(description = "signal 11 in libllama.so")
        assertNull("not the LiteRT library", infer(emptyList(), listOf(other), lastUsed = "GPU"))
    }

    @Test
    fun `a crash a marker already explains is not counted twice and the newest wins`() {
        val markerCrash = exit(2_000, ProcessExit.Kind.NATIVE_CRASH, description = "liblitertlm")
        val later = exit(6_000, ProcessExit.Kind.NATIVE_CRASH, exitPid = 8, description = "liblitertlm_jni.so")
        val crash = infer(listOf(marker(accelerator = "GPU")), listOf(markerCrash, later), lastUsed = "GPU")
        assertEquals(6_000L, crash?.atMs)
    }

    @Test
    fun `an armed record survives its stored form and the old bare marker does not decode`() {
        val work = ArmedWork(armedAtMs = 123, pid = 456)
        assertEquals(work, ArmedWork.decode(work.encode()))
        assertNull(ArmedWork.decode(true))
        assertNull(ArmedWork.decode("123"))
        assertNull(ArmedWork.decode(null))
    }

    @Test
    fun `a load ended by a memory kill or a native crash is a load kill`() {
        val work = ArmedWork(armedAt, pid)
        fun killAt(kind: ProcessExit.Kind) =
            NativeExitSweep.loadKillOf(work, listOf(exit(2_000, kind)), bootAtMs = 0L)?.timestampMs
        assertEquals(2_000L, killAt(ProcessExit.Kind.LOW_MEMORY))
        assertEquals("a memory kill reported as signal 9", 2_000L, killAt(ProcessExit.Kind.SIGKILL))
        assertEquals(2_000L, killAt(ProcessExit.Kind.NATIVE_CRASH))
        assertNull(killAt(ProcessExit.Kind.OTHER))
        assertNull(NativeExitSweep.loadKillOf(work, emptyList(), bootAtMs = 0L))
    }
}
