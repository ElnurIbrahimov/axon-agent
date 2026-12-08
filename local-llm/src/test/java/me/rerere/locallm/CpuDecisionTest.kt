package me.rerere.locallm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Who decides CPU versus GPU: the user's switch, a GPU crash inferred under the runtime version
 * in use now, or the device default. The old code had one key for all three: the crash sweep
 * wrote the user's switch, so one crash pinned the CPU for good and looked like a choice.
 */
class CpuDecisionTest {

    private val sdk = "0.13.1"
    private val crashNow = InferredGpuCrash(sdkVersion = sdk, appVersion = "app@1", atMs = 5_000, accelerator = "GPU")
    private val crashOldRuntime = crashNow.copy(sdkVersion = "0.12.0")

    private fun decide(user: Boolean?, crash: InferredGpuCrash?, default: Boolean = false) =
        CpuDecision.decide(userForceCpu = user, crash = crash, currentSdkVersion = sdk, defaultForceCpu = default)

    @Test
    fun `the user's CPU choice wins over an inferred crash and the default`() {
        val decision = decide(user = true, crash = crashNow, default = false)
        assertTrue(decision.forceCpu)
        assertEquals(CpuDecision.Source.USER, decision.source)
    }

    @Test
    fun `a GPU crash inferred under this runtime version puts the CPU on`() {
        val decision = decide(user = null, crash = crashNow, default = false)
        assertTrue(decision.forceCpu)
        assertEquals(CpuDecision.Source.CRASH, decision.source)
        assertEquals(crashNow, decision.crash)
    }

    @Test
    fun `a crash inferred under another runtime version does not count`() {
        val onGpuDevice = decide(user = null, crash = crashOldRuntime, default = false)
        assertFalse(onGpuDevice.forceCpu)
        assertEquals(CpuDecision.Source.DEVICE_DEFAULT, onGpuDevice.source)
        assertNull(onGpuDevice.crash)

        val onTensor = decide(user = null, crash = crashOldRuntime, default = true)
        assertTrue(onTensor.forceCpu)
        assertEquals(CpuDecision.Source.DEVICE_DEFAULT, onTensor.source)
    }

    @Test
    fun `with no choice and no crash the device default decides`() {
        assertEquals(CpuDecision(false, CpuDecision.Source.DEVICE_DEFAULT), decide(user = null, crash = null, default = false))
        assertEquals(CpuDecision(true, CpuDecision.Source.DEVICE_DEFAULT), decide(user = null, crash = null, default = true))
    }

    @Test
    fun `the user's GPU choice wins over a CPU default`() {
        val decision = decide(user = false, crash = null, default = true)
        assertFalse(decision.forceCpu)
        assertEquals(CpuDecision.Source.USER, decision.source)
    }

    @Test
    fun `a crash after the user chose the GPU keeps the CPU until the next retry`() {
        // Choosing the GPU clears the inferred crash, so a recorded one is newer than the
        // choice; going back to the GPU on every launch would crash again each time.
        val decision = decide(user = false, crash = crashNow, default = false)
        assertTrue(decision.forceCpu)
        assertEquals(CpuDecision.Source.CRASH, decision.source)
    }

    @Test
    fun `an inferred crash survives its stored form`() {
        assertEquals(crashNow, InferredGpuCrash.decode(crashNow.encode()))
        assertNull(InferredGpuCrash.decode(null))
        assertNull(InferredGpuCrash.decode("garbage"))
        // A separator inside the app version cannot break the record.
        val odd = crashNow.copy(appVersion = "2.8|odd")
        assertEquals("2.8/odd", InferredGpuCrash.decode(odd.encode())?.appVersion)
    }

    // -- AcceleratorStatus: what the tile and the Doctor say --

    private fun status(decision: CpuDecision, lastUsed: String?, failure: GpuInitFailure? = null) =
        AcceleratorStatus(decision = decision, lastUsed = lastUsed, gpuInitFailure = failure)

    private val wantsGpu = CpuDecision(false, CpuDecision.Source.DEVICE_DEFAULT)

    @Test
    fun `a CPU fallback recorded by an earlier run is display only, not a CPU decision`() {
        // The old provider fed the stored "CPU" back in as the preferred accelerator, so one
        // failed GPU start pinned the CPU. Now it only colours the status line.
        val notFailed = status(wantsGpu, lastUsed = "CPU")
        assertEquals(AcceleratorStatus.Kind.GPU_NEXT_LOAD, notFailed.kind)
        assertFalse(notFailed.decision.forceCpu)

        val failed = status(wantsGpu, lastUsed = "CPU", failure = GpuInitFailure(1, "OpenCL not found"))
        assertEquals(AcceleratorStatus.Kind.CPU_GPU_FAILED, failed.kind)
        assertTrue(failed.canRetryGpu)
    }

    @Test
    fun `status kinds and the retry button`() {
        assertEquals(AcceleratorStatus.Kind.GPU_IN_USE, status(wantsGpu, "GPU").kind)
        assertFalse(status(wantsGpu, "GPU").canRetryGpu)

        val userCpu = status(CpuDecision(true, CpuDecision.Source.USER), "CPU")
        assertEquals(AcceleratorStatus.Kind.CPU_USER, userCpu.kind)
        assertFalse("the user's own choice is not second-guessed", userCpu.canRetryGpu)

        val crashed = status(CpuDecision(true, CpuDecision.Source.CRASH, crashNow), "GPU")
        assertEquals(AcceleratorStatus.Kind.CPU_CRASH, crashed.kind)
        assertTrue(crashed.canRetryGpu)

        val tensor = status(CpuDecision(true, CpuDecision.Source.DEVICE_DEFAULT), null)
        assertEquals(AcceleratorStatus.Kind.CPU_DEFAULT, tensor.kind)
        assertTrue(tensor.canRetryGpu)
    }

    @Test
    fun `a GPU start failure keeps one short line`() {
        val reason = GpuInitFailure.summarize("\n  Failed to create engine: INTERNAL: no OpenCL\n  at frame 2\n")
        assertEquals("Failed to create engine: INTERNAL: no OpenCL", reason)
        assertEquals(200, GpuInitFailure.summarize("x".repeat(500)).length)
        val stored = GpuInitFailure(42, "a|b")
        assertEquals(stored, GpuInitFailure.decode(stored.encode()))
        assertNull(GpuInitFailure.decode("no-time"))
    }
}
