package me.rerere.llamacpp

/**
 * The sampling a model's own card recommends, for what the assistant leaves unset: a temperature
 * or top-p the assistant set is its own, and top-k and the repeat penalty, which an assistant has
 * no setting for, always come from here. Null fields leave llama.cpp's defaults (temperature 0.8,
 * top-p 0.95, top-k 40, no repeat penalty).
 */
data class SamplerDefaults(
    val temperature: Float? = null,
    val topP: Float? = null,
    /** 0 turns top-k off. */
    val topK: Int? = null,
    val repeatPenalty: Float? = null,
) {
    companion object {
        /**
         * The defaults for a model of [architecture], the GGUF's `general.architecture` (the
         * runtime reads it from the file, so a renamed file keeps its defaults), or null for an
         * architecture without any.
         */
        fun forArchitecture(architecture: String?): SamplerDefaults? = when (architecture) {
            // Spark-X2.6.
            "spark2_5" -> SamplerDefaults(temperature = 1.0f, topP = 0.95f, topK = 0)
            // Nanbeige4.3.
            "nanbeige" -> SamplerDefaults(temperature = 0.6f, topP = 0.95f, topK = 20)
            // LFM3.
            "lfm3" -> SamplerDefaults(temperature = 0.1f, topK = 50, repeatPenalty = 1.1f)
            else -> null
        }
    }
}
