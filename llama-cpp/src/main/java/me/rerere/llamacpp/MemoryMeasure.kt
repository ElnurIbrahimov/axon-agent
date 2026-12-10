package me.rerere.llamacpp

import org.json.JSONObject

/**
 * What one dry run of a load measured ([LlamaCppJni.nativeMeasureMemory]): the model and a
 * context of [nCtx] tokens with one cache type, made exactly as [LlamaCppRuntime.load] makes them
 * but with nothing allocated. The figures are llama.cpp's own, not an estimate from the metadata,
 * so a looped model's repeated layers, a hybrid's recurrent state and the CPU's repacked weights
 * are all counted as the load will hold them.
 */
data class MemoryMeasure(
    /** The context size the dry run made. */
    val nCtx: Int,
    /** The weights as loaded, repacked copies included. */
    val weightsBytes: Long,
    /** The KV cache, and the recurrent state of a model that has one. A sliding window's cache
     *  holds its window and one batch, not the whole context, unless one window's state would not
     *  fit the checkpoints' cap ([PromptCheckpoints.keepsWindowWhole]). */
    val cacheBytes: Long,
    /** The compute buffers. */
    val computeBytes: Long,
    val nCtxTrain: Int,
    /** The sliding window in tokens, 0 for a model without one. */
    val slidingWindow: Int,
    /** True for a recurrent or hybrid model. */
    val recurrent: Boolean,
    /** GGUF `general.architecture`, such as "spark2_5"; empty when the file names none. */
    val architecture: String,
) {
    /** All the load holds in memory at once. */
    val residentBytes: Long get() = weightsBytes + cacheBytes + computeBytes

    /** Whether every layer attends over the whole context: no sliding window, no recurrent state. */
    val dense: Boolean get() = slidingWindow <= 0 && !recurrent

    companion object {
        /** Reads [LlamaCppJni.nativeMeasureMemory]'s JSON. */
        fun fromJson(json: String): MemoryMeasure {
            val o = JSONObject(json)
            return MemoryMeasure(
                nCtx = o.getInt("n_ctx"),
                weightsBytes = o.getLong("weights_bytes"),
                cacheBytes = o.getLong("cache_bytes"),
                computeBytes = o.getLong("compute_bytes"),
                nCtxTrain = o.getInt("n_ctx_train"),
                slidingWindow = o.optInt("sliding_window", 0),
                recurrent = o.optBoolean("recurrent", false),
                architecture = o.optString("architecture", ""),
            )
        }
    }
}
