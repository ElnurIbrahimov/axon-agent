package me.rerere.locallm

import org.junit.Assert.assertEquals
import org.junit.Test

class AcceleratorProbeTest {

    // -- pickLiteRt: the GPU unless the CPU is chosen or inferred --

    @Test fun `LiteRT asks for the GPU when the CPU is not forced`() {
        assertEquals("GPU", AcceleratorProbe.pickLiteRt(forceCpu = false))
    }

    @Test fun `LiteRT asks for the CPU when the CPU is forced`() {
        assertEquals("CPU", AcceleratorProbe.pickLiteRt(forceCpu = true))
    }

    // -- defaultForceCpu: GPU is the default everywhere except the Google Tensor crash class --

    @Test fun `defaultForceCpu is true for Google Tensor by SOC manufacturer`() {
        assertEquals(true, AcceleratorProbe.defaultForceCpu("Google", "Tensor G3"))
        assertEquals(true, AcceleratorProbe.defaultForceCpu("google", "Tensor G5"))
    }

    @Test fun `defaultForceCpu is true when only the SOC model names Tensor`() {
        assertEquals(true, AcceleratorProbe.defaultForceCpu("UNKNOWN", "Tensor G2"))
    }

    @Test fun `defaultForceCpu is false for Qualcomm`() {
        assertEquals(false, AcceleratorProbe.defaultForceCpu("QTI", "SM7325"))
        // Snapdragon 8 Gen 1 (Galaxy S22 Ultra).
        assertEquals(false, AcceleratorProbe.defaultForceCpu("QTI", "SM8450"))
    }

    @Test fun `defaultForceCpu is false for non-Tensor vendors`() {
        assertEquals(false, AcceleratorProbe.defaultForceCpu("Samsung", "Exynos 2400"))
        assertEquals(false, AcceleratorProbe.defaultForceCpu("MediaTek", "Dimensity 9300"))
    }

    @Test fun `defaultForceCpu is false when SOC info is unavailable`() {
        // Pre-API-31 devices report null SOC_* - no Tensor device runs an OS that old.
        assertEquals(false, AcceleratorProbe.defaultForceCpu(null, null))
    }
}
