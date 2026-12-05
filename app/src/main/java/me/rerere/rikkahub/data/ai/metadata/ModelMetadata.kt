package me.rerere.rikkahub.data.ai.metadata

import kotlinx.serialization.Serializable

/**
 * Projection of one models.dev entry. Prices are in USD per MILLION tokens, exactly as the
 * source publishes them; conversion to per-token happens at the [Model] boundary.
 */
@Serializable
data class ModelMetadata(
    val id: String,
    val name: String = "",
    val contextLength: Int? = null,
    val maxOutputTokens: Int? = null,
    val inputPricePerMTok: Double? = null,
    val outputPricePerMTok: Double? = null,
    val cachedReadPricePerMTok: Double? = null,
    val cacheWritePricePerMTok: Double? = null,
    val releaseDate: String? = null,
    /**
     * Capability fields models.dev already publishes; they used to be dropped
     * at projection time, so the enrichment cache could never fill abilities/modalities.
     */
    val supportsTools: Boolean? = null,
    val supportsReasoning: Boolean? = null,
    val supportsAttachment: Boolean? = null,
)

/** Cached snapshot of the models.dev projection. Key: "<providerKey>/<modelId>". */
@Serializable
data class ModelMetadataCache(
    val fetchedAt: Long = 0L,
    val source: String = "models.dev",
    val entries: Map<String, ModelMetadata> = emptyMap(),
) {
    companion object {
        val EMPTY = ModelMetadataCache()
    }
}
