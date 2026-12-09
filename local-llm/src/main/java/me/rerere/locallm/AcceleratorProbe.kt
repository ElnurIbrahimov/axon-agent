package me.rerere.locallm

/**
 * Picks the accelerator for the LiteRT runtime.
 *
 * There is nothing to probe: the GPU is the only accelerator this build can use. No QNN delegate
 * library ships, so a QNN probe never succeeded, and LiteRT has no NNAPI backend (that label fell
 * through to the CPU). The choice is therefore the GPU unless the CPU was chosen or inferred
 * ([LocalRuntimePreferences.cpuDecision]); a GPU that fails to start falls back to the CPU inside
 * the runtime, for that process only.
 */
object AcceleratorProbe {

    fun pickLiteRt(forceCpu: Boolean): String = if (forceCpu) "CPU" else "GPU"

    /**
     * Whether LiteRT should DEFAULT to the CPU on a device, before the user has chosen anything
     * with the GPU switch and before any GPU crash was detected.
     *
     * GPU is the fast path and works on the vast majority of devices - typically 3-10x
     * faster than CPU for these models. The one known-bad class is Google Tensor (Pixel
     * 6 and later): LiteRT-LM 0.11.0's GPU/NNAPI path has a native SIGSEGV there. For
     * that SoC family we keep CPU as the safe default; every other device defaults to
     * GPU and gets the speedup out of the box.
     *
     * This is only the *initial* default. A native GPU crash on any device is still detected at
     * the next launch (the runtime's crash markers, read by the app's launch sweep, record an
     * inferred CPU), and the runtime falls back to the CPU in-process when the GPU fails to
     * start. So a wrong guess here self-corrects; it is never load-bearing for safety.
     *
     * @param socManufacturer `Build.SOC_MANUFACTURER` (API 31+), or null on older devices.
     * @param socModel `Build.SOC_MODEL` (API 31+), or null on older devices.
     */
    fun defaultForceCpu(socManufacturer: String?, socModel: String?): Boolean {
        // Google Tensor SoCs report SOC_MANUFACTURER = "Google"; SOC_MODEL is checked as a
        // belt-and-braces signal ("Tensor G1".."Tensor G5"). Any positive match keeps the
        // conservative CPU default. Everything else - including pre-API-31 devices where
        // both args are null (no Google Tensor device runs an OS that old) - gets GPU.
        return socManufacturer?.equals("Google", ignoreCase = true) == true ||
            socModel?.contains("Tensor", ignoreCase = true) == true
    }
}
