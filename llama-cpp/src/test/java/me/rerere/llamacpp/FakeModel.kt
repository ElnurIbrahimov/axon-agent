package me.rerere.llamacpp

/**
 * A model as dry runs of its load would measure it: [weightsBytes] of weights, an f16 cache of
 * [f16CacheBytesPerToken] a context token (a q8_0 one takes 34/64 of that, as llama.cpp's q8_0
 * blocks do), [computeBytes] of compute buffers. The default is roughly a 2.6 GB model with 26
 * layers of 4 KV heads of 256: 104 KiB of f16 cache a token. Records every size it was measured at.
 */
class FakeModel(
    val weightsBytes: Long = 2_600_000_000L,
    val f16CacheBytesPerToken: Long = 26L * 4 * 256 * 2 * 2,
    val computeBytes: Long = 300_000_000L,
    val nCtxTrain: Int = 32768,
    val slidingWindow: Int = 0,
    val recurrent: Boolean = false,
    val architecture: String = "llama",
) {
    val measured = mutableListOf<Pair<Int, KvCacheType>>()

    fun cacheBytesPerToken(cache: KvCacheType): Long =
        if (cache == KvCacheType.F16) f16CacheBytesPerToken else f16CacheBytesPerToken * 34 / 64

    /** What the load holds at [nCtx] with [cache]. */
    fun residentAt(nCtx: Int, cache: KvCacheType): Long = weightsBytes + cacheBytesPerToken(cache) * nCtx + computeBytes

    @Synchronized
    fun measure(nCtx: Int, cache: KvCacheType): MemoryMeasure {
        measured += nCtx to cache
        return MemoryMeasure(
            nCtx = nCtx,
            weightsBytes = weightsBytes,
            cacheBytes = cacheBytesPerToken(cache) * nCtx,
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
