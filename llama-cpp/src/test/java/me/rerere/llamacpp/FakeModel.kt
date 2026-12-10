package me.rerere.llamacpp

/**
 * A model as dry runs of its load would measure it: [weightsBytes] of weights, an f16 cache of
 * [f16CacheBytesPerToken] a context token (a q8_0 one takes 34/64 of that, as llama.cpp's q8_0
 * blocks do) plus [constantCacheBytes] that do not grow with the context (a window cache, a
 * recurrent state), [computeBytes] of compute buffers. The default is roughly a 2.6 GB model with
 * 26 layers of 4 KV heads of 256: 104 KiB of f16 cache a token. Records every size it was measured at.
 */
class FakeModel(
    val weightsBytes: Long = 2_600_000_000L,
    val f16CacheBytesPerToken: Long = 26L * 4 * 256 * 2 * 2,
    val computeBytes: Long = 300_000_000L,
    val nCtxTrain: Int = 32768,
    val slidingWindow: Int = 0,
    val recurrent: Boolean = false,
    val architecture: String = "llama",
    val constantCacheBytes: Long = 0L,
) {
    val measured = mutableListOf<Pair<Int, KvCacheType>>()

    fun cacheBytesPerToken(cache: KvCacheType): Long =
        if (cache == KvCacheType.F16) f16CacheBytesPerToken else f16CacheBytesPerToken * 34 / 64

    /** The room a plan keeps for this model's checkpoints: what three of them take, each at most
     *  [constantCacheBytes], up to [PromptCheckpoints.MAX_BYTES]; none for a dense cache. */
    val checkpointBytes: Long
        get() = if (slidingWindow > 0 || recurrent) {
            minOf(PromptCheckpoints.MAX_BYTES, PromptCheckpoints.MAX_COUNT * constantCacheBytes)
        } else {
            0L
        }

    /** What a plan of this model holds at [nCtx] with [cache]: the load the dry runs measure, and
     *  the room for its checkpoints. */
    fun residentAt(nCtx: Int, cache: KvCacheType): Long =
        weightsBytes + cacheBytesPerToken(cache) * nCtx + constantCacheBytes + computeBytes + checkpointBytes

    @Synchronized
    fun measure(nCtx: Int, cache: KvCacheType): MemoryMeasure {
        measured += nCtx to cache
        return MemoryMeasure(
            nCtx = nCtx,
            weightsBytes = weightsBytes,
            cacheBytes = cacheBytesPerToken(cache) * nCtx + constantCacheBytes,
            computeBytes = computeBytes,
            nCtxTrain = nCtxTrain,
            slidingWindow = slidingWindow,
            recurrent = recurrent,
            architecture = architecture,
        )
    }

    /** [measure] by the cache type's id, as [LlamaCppNative.measureMemory] is asked. */
    fun measure(nCtx: Int, cacheTypeK: String): MemoryMeasure =
        measure(nCtx, KvCacheType.entries.first { it.id == cacheTypeK })
}
