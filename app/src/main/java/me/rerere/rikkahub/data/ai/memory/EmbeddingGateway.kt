package me.rerere.rikkahub.data.ai.memory

/**
 * Wire-up round - the seam between memory storage and the embedding provider. The
 * repository depends on this interface so semantic recall is testable in JVM tests
 * (no Android provider stack) and so a future alternative embedder can slot in.
 */
interface EmbeddingGateway {
    /** Fire-and-forget: embed a freshly written/edited memory. */
    fun enqueue(memoryId: Int, content: String)

    /** Embed a query string. Null = no embedding model configured / failure. */
    suspend fun embedText(text: String): FloatArray?

    /** Embed up to [batchSize] rows missing a vector or from a previous model; returns how many were stored. */
    suspend fun backfill(batchSize: Int): Int

    /**
     * Tri-state backfill so callers can tell "nothing needed" apart from
     * "the provider call failed". The default adapts [backfill] (existing fakes stay
     * valid); the real service overrides with the detailed version.
     */
    suspend fun backfillDetailed(batchSize: Int): BackfillOutcome {
        val stored = backfill(batchSize)
        return if (stored > 0) BackfillOutcome.Stored(stored) else BackfillOutcome.NothingNeeded
    }

    /** Outcome of a [backfillDetailed] pass. */
    sealed interface BackfillOutcome {
        data class Stored(val count: Int) : BackfillOutcome
        data object NothingNeeded : BackfillOutcome
        data class CallFailed(val cause: Throwable?) : BackfillOutcome
    }

    /**
     * The key of the space [embedText] vectors come from right now (the real service: provider,
     * model and dimensions), or null when no embedding model resolves. Used to exclude
     * foreign-space blobs from ranking and to tell "nothing to re-index" apart from "no model
     * configured".
     */
    suspend fun currentModelId(): String?
}
