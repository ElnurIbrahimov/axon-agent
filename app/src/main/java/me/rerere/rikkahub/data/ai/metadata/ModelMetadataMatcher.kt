package me.rerere.rikkahub.data.ai.metadata

/**
 * Resolves an app-side model id (e.g. "deepseek-v4-flash", "claude-opus-4-5",
 * "google/gemini-2.5-flash") against a models.dev projection. Provider-scoped first;
 * a global exact match is accepted only when unique; ambiguity always resolves to null -
 * enrichment must never guess.
 */
object ModelMetadataMatcher {
    private const val MIN_SUFFIX_LEN = 4

    fun normalize(modelId: String): String = modelId
        .lowercase()
        .substringAfterLast('/')
        .replace('.', '-')

    fun find(
        entries: Map<String, ModelMetadata>,
        providerKeys: List<String>,
        modelId: String,
        /** Budget decisions must not inherit another provider's window. */
        allowGlobalFallback: Boolean = true,
    ): ModelMetadata? {
        val target = normalize(modelId)
        if (target.isBlank()) return null
        val scoped = providerKeys.asSequence()
            .flatMap { key -> entries.asSequence().filter { it.key.startsWith("$key/") }.map { it.value } }
            .toList()
        scoped.firstOrNull { normalize(it.id) == target }?.let { return it }
        if (target.length >= MIN_SUFFIX_LEN) {
            val suffixHits = scoped.filter { normalize(it.id).endsWith(target) }
            if (suffixHits.size == 1) return suffixHits.single()
        }
        if (!allowGlobalFallback) return null
        val global = entries.values.filter { normalize(it.id) == target }
        return if (global.size == 1) global.single() else null
    }
}
