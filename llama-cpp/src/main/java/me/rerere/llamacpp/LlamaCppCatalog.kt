package me.rerere.llamacpp

/**
 * A curated GGUF the Settings -> Local · llama.cpp picker offers. Mirrors
 * `me.rerere.locallm.litert.LiteRtCatalogEntry`'s shape, minus its `config()`, which returns a
 * LiteRT-specific config type llama.cpp has no equivalent for.
 */
data class LlamaCppCatalogEntry(
    val displayName: String, // e.g. "LFM3 1.7B"
    val repo: String,        // HuggingFace repo path, e.g. "LiquidAI/LFM3-1.7B-GGUF"
    /**
     * The repo commit (40 hex characters) [file] is downloaded from. A commit never changes, so
     * [sizeBytes] and [sha256] stay true for the URL, and `ModelInstall.download` resumes an
     * interrupted download only from a commit: `main` can move to another upload between a
     * download and its resume.
     */
    val revision: String,
    val file: String,        // File inside the repo, e.g. "LFM3-1.7B-QAD-Q4_0.gguf"
    val sizeBytes: Long,
    /**
     * The device RAM, in GB, this model needs in total: its weights, a 4K-token cache and the
     * compute buffers, rounded up to the RAM class of the phones that hold that next to Android
     * and the app.
     */
    val minMemGb: Int,
    /**
     * Optional SHA-256 of the exact file `resolveUrl()` serves.
     * `ModelInstall.download` verifies it and deletes the partial on mismatch. Null means
     * "no catalog checksum yet" (verification skipped, availability unchanged).
     */
    val sha256: String? = null,
    val tags: List<String> = emptyList(),
    /** The languages the model card lists, as language tags ("en", "zh"). */
    val languages: List<String> = emptyList(),
) {
    /** Download URL on HuggingFace's `resolve` path at [revision]. Same format `ModelInstall`
     *  already normalises and validates. */
    fun resolveUrl(): String = "https://huggingface.co/$repo/resolve/$revision/$file"
}

object LlamaCppCatalog {
    /**
     * Curated picker list, smallest file first: the default download is the first entry, so it
     * has to be the one the most phones can hold.
     *
     * Entry criteria: the model's own chat template declares tool support (the agent loop
     * depends on it), the model fits a mid-range phone at the planner's smallest context with a
     * real tool set attached, and the repo is public and ungated. The quantisation is Q4_0, the
     * fastest format on a phone's CPU, unless the publisher's quantisation-aware build comes in
     * another format.
     *
     * Every entry is pinned to a commit, with the file's exact size and LFS SHA-256 as the
     * HuggingFace API reports them at that commit. A wrong repo, commit or file name 404s on the
     * first download, and a wrong size or digest fails it, so never edit an entry without
     * checking it again: `node tools/check-model-catalog.mjs` asks the API about every entry.
     *
     * The tags are what each file's own `tokenizer.chat_template` supports: all three switch
     * thinking on and off (`enable_thinking`, a `<think>` block) and render tools into the
     * prompt. A file installed from an earlier version of this list keeps working: an installed
     * model's abilities come from its own template, never from its absence here.
     */
    val ENTRIES: List<LlamaCppCatalogEntry> = listOf(
        LlamaCppCatalogEntry(
            displayName = "LFM3 1.7B",
            repo = "LiquidAI/LFM3-1.7B-GGUF",
            revision = "cd0c74c575b5c416f3011b5b4c298077f26ca8c2",
            // Liquid's quantisation-aware (QAD) build, trained to win back what Q4_0 loses.
            file = "LFM3-1.7B-QAD-Q4_0.gguf",
            sha256 = "43a7d09a0e9cba91b63eb7052488b9564569bddfd65754d2e426465e572a7452",
            sizeBytes = 1_049_615_680L,
            // About 1.4 GB loaded at 4K: 1.05 GB of weights, under 0.1 GB of cache (13 of its 24
            // layers are short convolutions that keep only a few tokens) and the compute buffers.
            minMemGb = 4,
            tags = listOf("thinking", "tools"),
            languages = listOf(
                "en", "ar", "zh", "fr", "de", "it", "ja", "ko", "pt", "es", "vi", "th", "id", "hi", "ru", "pl",
            ),
        ),
        LlamaCppCatalogEntry(
            displayName = "Spark-X2.6 4B",
            // bartowski's importance-matrix quantisation, calibrated on tool-calling and reasoning
            // chats rendered through this model's own template.
            repo = "bartowski/Spark-X2.6-4B-GGUF",
            revision = "17682e38297a4510899b12a95ab3d8dcebc674e5",
            file = "Spark-X2.6-4B-Q4_0.gguf",
            sha256 = "11cb688da063865c23bf8e0a40e2ad1e30af26ba5545e8e3c4d48367a76edc26",
            sizeBytes = 2_412_137_088L,
            // About 3.3 GB loaded at 4K: 2.4 GB of weights, a cache of up to 0.6 GB (4 KiB per
            // token in each of 36 layers) and the compute buffers. A 6 GB phone rarely has that free.
            minMemGb = 8,
            tags = listOf("thinking", "tools"),
            languages = listOf("en", "zh"),
        ),
        LlamaCppCatalogEntry(
            displayName = "Nanbeige4.3 3B",
            repo = "Nanbeige/Nanbeige4.3-3B-GGUF",
            revision = "fe50591c889c2beeb957f0bc39a9bec23783846f",
            // The official repo publishes no Q4_0. Its Q4_K_M is the quantisation-aware build,
            // which a Q4_0 made from the full weights would lose.
            file = "Nanbeige4.3-3B-Q4_K_M.gguf",
            sha256 = "13e6af49c47760a4f05cb438ca6d0828ff351f937e9f3fd78ae87a54b23c67d8",
            sizeBytes = 2_793_675_360L,
            // About 3.9 GB loaded at 4K: 2.8 GB of weights, a 0.7 GB cache (its 22 layers run
            // twice, so 44 keep one) and the compute buffers. The model card also names 8 GB.
            minMemGb = 8,
            tags = listOf("thinking", "tools"),
            languages = listOf("en", "zh"),
        ),
    )
}
