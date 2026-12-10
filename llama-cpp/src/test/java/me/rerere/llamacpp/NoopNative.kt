package me.rerere.llamacpp

/**
 * Reusable [LlamaCppNative] stub with a harmless default for every member, so a test can
 * do `object : LlamaCppNative by NoopNative() { override fun ... }` and override only the
 * calls it actually cares about. Every file measures as [model].
 */
class NoopNative(val model: FakeModel = FakeModel()) : LlamaCppNative {
    /** Shorthand for a [FakeModel] trained to [nCtxTrain] and otherwise the default. */
    constructor(nCtxTrain: Int) : this(FakeModel(nCtxTrain = nCtxTrain))

    override fun loadModel(path: String, onProgress: (Float) -> Unit): Long = 1L
    override fun freeModel(handle: Long) {}
    override fun measureMemory(
        path: String,
        nCtx: Int,
        nBatch: Int,
        nUBatch: Int,
        cacheTypeK: String,
        cacheTypeV: String,
        checkpoints: Boolean,
    ): MemoryMeasure? = model.measure(nCtx, cacheTypeK)

    override fun createContext(
        modelHandle: Long,
        nCtx: Int,
        nBatch: Int,
        nUBatch: Int,
        cacheTypeK: String,
        cacheTypeV: String,
        nThreads: Int,
        checkpoints: Boolean,
    ): Long = 2L

    override fun freeContext(handle: Long) {}
    override fun cancelGeneration(handle: Long) {}
    override fun resetCancel(handle: Long) {}
    override fun applyTemplate(modelHandle: Long, requestJson: String): String = "{}"
    override fun generate(
        ctxHandle: Long,
        modelHandle: Long,
        appliedTemplateJson: String,
        maxTokens: Int,
        onProgress: (done: Int, total: Int) -> Unit,
        onStats: (GenerationStats) -> Unit,
        onPiece: (String) -> Boolean,
    ): GenerationStop = GenerationStop.END

    override fun parseChat(text: String, isPartial: Boolean, parser: String): String = "{}"
}
