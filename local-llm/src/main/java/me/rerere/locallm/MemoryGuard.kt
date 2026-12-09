package me.rerere.locallm

import android.app.ActivityManager
import android.content.Context

/**
 * Bounds-check before loading a local model into memory. Loading a 4 GB model file on
 * a device with 2 GB free OOMs the app on the next allocation; we want a clean refusal
 * envelope instead. The 0.7 multiplier leaves headroom for the runtime's own
 * working memory (KV cache, sampling buffers, intermediate tensors).
 */
object MemoryGuard {

    /** Fraction of free RAM we'll spend on the model file itself. The remaining 30%
     *  buffers the runtime's own working memory (KV cache, sampling buffers, intermediate
     *  tensors). Surfaced as `requiredFreeBytes` on TooLarge so the UI can present a
     *  consistent comparison instead of silently subtracting the headroom. */
    private const val MODEL_BUDGET_FRACTION = 0.7

    /** Fraction of free RAM a measured load may take: the weights, the cache and the compute
     *  buffers together, as a dry run of the load counts them. Those are what the 30% above is
     *  headroom for, so a measured figure keeps only a margin for the app's own allocations and
     *  the measurement's error. Free RAM on Android reads low as well: it leaves out what the
     *  system frees by stopping background apps. */
    const val MEASURED_LOAD_FRACTION = 0.85

    sealed class Decision {
        data object Ok : Decision()
        data class TooLarge(
            val modelFileBytes: Long,
            val availMemBytes: Long,
            /** Total free RAM the user actually needs (model file + ~30% runtime
             *  headroom). Computing this here keeps the headroom multiplier in one
             *  place and lets the UI render a coherent "need X but only Y" message. */
            val requiredFreeBytes: Long,
        ) : Decision()
    }

    /**
     * Pure decision function exposed for unit testing. The Android-aware overload
     * below reads availMem from ActivityManager and delegates here.
     */
    fun decide(modelFileBytes: Long, availMemBytes: Long): Decision =
        decideWithin(modelFileBytes, availMemBytes, MODEL_BUDGET_FRACTION)

    /**
     * [decide] for a load measured whole ([MEASURED_LOAD_FRACTION]): the weights, the cache and
     * the compute buffers, not a model file's size. TooLarge carries that load as modelFileBytes.
     */
    fun decideMeasured(loadBytes: Long, availMemBytes: Long): Decision =
        decideWithin(loadBytes, availMemBytes, MEASURED_LOAD_FRACTION)

    private fun decideWithin(modelFileBytes: Long, availMemBytes: Long, fraction: Double): Decision {
        val budget = (availMemBytes * fraction).toLong()
        if (modelFileBytes <= budget) return Decision.Ok
        // Inverse of the budget formula: ceil(modelBytes / fraction). Using ceil so the
        // reported number is never lower than what would actually be required.
        val required = ((modelFileBytes / fraction) + 0.5).toLong()
        return Decision.TooLarge(
            modelFileBytes = modelFileBytes,
            availMemBytes = availMemBytes,
            requiredFreeBytes = required,
        )
    }

    /**
     * Production entry point. Reads the live availMem from ActivityManager.
     */
    fun canLoad(context: Context, modelFileBytes: Long): Decision {
        val info = ActivityManager.MemoryInfo()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.getMemoryInfo(info)
        return decide(modelFileBytes, info.availMem)
    }

    /** Total physical RAM in GiB, used by the catalog's `minDeviceMemoryGb` hard gate. */
    fun deviceTotalMemoryGb(context: Context): Int {
        val info = ActivityManager.MemoryInfo()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.getMemoryInfo(info)
        return (info.totalMem / BYTES_PER_GIB).toInt()
    }

    private const val BYTES_PER_GIB = 1024.0 * 1024 * 1024
}

/**
 * Thrown by the runtime when the memory guard refuses a load. It is
 * deliberately a distinct type so provider error translation preserves the actionable text
 * instead of wrapping it as an opaque SDK failure, and so the UI can offer the "load anyway"
 * confirmation for exactly this case.
 */
class LocalModelTooLargeException(
    val modelFileBytes: Long,
    val availMemBytes: Long,
    val requiredFreeBytes: Long,
) : IllegalStateException(
    "This model needs about ${requiredFreeBytes / 1_000_000} MB of free memory " +
        "(model file ${modelFileBytes / 1_000_000} MB, only ${availMemBytes / 1_000_000} MB " +
        "available). Close other apps, pick a smaller model, or confirm loading anyway in " +
        "Settings → Local.",
)
