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

    /** The phone's memory in GB as it is sold ([marketedMemoryGb]), for the catalogs' minimum-memory gates. */
    fun deviceTotalMemoryGb(context: Context): Int = marketedMemoryGb(deviceTotalMemoryBytes(context))

    /** The memory Android reports for the phone, in bytes: the physical memory less what the system keeps for itself. */
    fun deviceTotalMemoryBytes(context: Context): Long {
        val info = ActivityManager.MemoryInfo()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.getMemoryInfo(info)
        return info.totalMem
    }

    /**
     * The memory a phone is sold with, in GB, from the total Android reports ([totalBytes]): the
     * smallest of [MARKETED_SIZES_GB] the reading does not pass, or the reading rounded up past the
     * last. The system keeps part of the physical memory for itself, so an "8 GB" phone reports 7.3
     * to 7.6 GiB and a "12 GB" one about 11.2. Rounded down to whole GiB those read 7 and 11, and a
     * gate sized for 8 GB refused the very phones it was sized for.
     */
    fun marketedMemoryGb(totalBytes: Long): Int {
        val gib = totalBytes / BYTES_PER_GIB
        return MARKETED_SIZES_GB.firstOrNull { gib <= it } ?: kotlin.math.ceil(gib).toInt()
    }

    /** Why a model may not suit this phone, judged before its file is downloaded. */
    sealed class InstallWarning {
        /** The catalog sizes the model for phones of at least [minGb] GB; this one has [deviceGb]
         *  ([marketedMemoryGb]). */
        data class BelowMinimum(val minGb: Int, val deviceGb: Int) : InstallWarning()

        /** The file alone needs more free memory than the phone has free now ([decide]). */
        data class TooLargeNow(val tooLarge: Decision.TooLarge) : InstallWarning()
    }

    /**
     * What to tell the owner before a model of [fileBytes] is downloaded, or null when nothing. A
     * catalog entry ([minMemGb] set) is judged by its minimum alone: the catalog sized it for
     * phones of that memory, whatever is free at the moment. A file with no minimum is judged by
     * the memory free now ([decide]), counting [reclaimableBytes] as free: what a model loaded now
     * holds, which a load gives back first. Either is a warning, not a refusal: the load measures
     * what it really needs.
     */
    fun installWarning(
        fileBytes: Long,
        minMemGb: Int?,
        deviceGb: Int,
        availMemBytes: Long,
        reclaimableBytes: Long = 0L,
    ): InstallWarning? {
        if (minMemGb != null) {
            return if (minMemGb > deviceGb) InstallWarning.BelowMinimum(minMemGb, deviceGb) else null
        }
        val free = availMemBytes + reclaimableBytes.coerceAtLeast(0L)
        return (decide(fileBytes, free) as? Decision.TooLarge)?.let { InstallWarning.TooLargeNow(it) }
    }

    /** The memory Android reports free now, in bytes ([canLoad] reads the same). */
    fun availableMemoryBytes(context: Context): Long {
        val info = ActivityManager.MemoryInfo()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.getMemoryInfo(info)
        return info.availMem
    }

    /** The memory sizes phones are sold with, in GB. */
    private val MARKETED_SIZES_GB = listOf(1, 2, 3, 4, 6, 8, 10, 12, 16, 18, 24, 32, 48, 64)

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
