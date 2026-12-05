package me.rerere.locallm.litert

/** A single curated entry the Settings → Local · LiteRT picker shows. Joins the
 *  download identity (HuggingFace repo + file) with the config defaults so picking
 *  an entry is one-shot: download + config in one user action. */
data class LiteRtCatalogEntry(
    val displayName: String,         // e.g. "Gemma 4 E2B"
    val modelId: String,             // HuggingFace repo path, e.g. "litert-community/gemma-4-E2B-it-litert-lm"
    val modelFile: String,           // File inside the repo, e.g. "gemma-4-E2B-it.litertlm"
    val description: String,         // Markdown-friendly one-liner
    val sizeBytes: Long,
    val minDeviceMemoryGb: Int,
    /**
     * Optional SHA-256 of the exact file `resolveUrl()` serves.
     * `ModelInstall.download` verifies it and deletes the partial on mismatch. Null means
     * "no catalog checksum yet" (verification skipped, availability unchanged).
     */
    val sha256: String? = null,
    val recommended: Boolean = false, // Marks a "good default pick" for its size class
    val tags: List<String> = emptyList(), // ["multimodal", "thinking"], for chips in UI
) {
    /** Pre-built download URL on HuggingFace's `resolve` path. Same format ModelInstall already validates. */
    fun resolveUrl(): String = "https://huggingface.co/$modelId/resolve/main/$modelFile"

    /** Lookup the matching config defaults. */
    fun config(): LiteRtModelConfig = LiteRtModelDefaults.forModelFile(modelFile)
}

object LiteRtCatalog {
    /**
     * Curated picker list, ordered by HuggingFace download count (most-downloaded first).
     *
     * Sourced from the `litert-community` org (281 repos as of 2026-07-29), filtered to the
     * ten most-downloaded models that satisfy all three requirements:
     *
     *  1. **Tool-calling capable.** RikkaHub is an agent: a model that cannot call tools is
     *     close to useless here. Verified objectively by reading each *base* model's chat
     *     template and confirming it accepts a `tools` argument and emits tool calls, rather
     *     than trusting marketing copy. This is what excluded
     *     `DeepSeek-R1-Distill-Qwen-1.5B` (77k downloads, a reasoning distillation with no
     *     `tools` handling at all) and both `SmolLM2-*-Instruct` sizes (19k + 6k).
     *  2. **Installable.** The repo must be ungated: the downloader is a plain HTTP client
     *     with no HuggingFace token, so a gated repo returns 401 and the install fails.
     *     This excluded `Gemma3-1B-IT`, `gemma-3-270m-it`, and
     *     `functiongemma-270m-ft-mobile-actions`, all `gated: auto`. FunctionGemma is a
     *     purpose-built function-calling model and is the first thing to add here if we ever
     *     support HuggingFace tokens.
     *  3. **Ships a `.litertlm` asset.** `Qwen2.5-0.5B-Instruct` and `TinyLlama-1.1B-Chat`
     *     publish only the older `.task` format.
     *
     * Sizes are the real byte sizes of the referenced file, read from the HuggingFace tree
     * API, so the pre-download memory check compares against the truth.
     */
    val ENTRIES: List<LiteRtCatalogEntry> = listOf(
        LiteRtCatalogEntry(
            displayName = "Gemma 4 E2B",
            modelId = "litert-community/gemma-4-E2B-it-litert-lm",
            modelFile = "gemma-4-E2B-it.litertlm",
            sha256 = "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c",
            description = "Google's on-device flagship. Understands images and audio, thinks before answering, and supports up to 32K context. The best all-round pick if your device has the memory.",
            sizeBytes = 2_588_147_712L,
            minDeviceMemoryGb = 8,
            recommended = true,
            tags = listOf("multimodal", "thinking", "tools"),
        ),
        LiteRtCatalogEntry(
            displayName = "Gemma 4 E4B",
            modelId = "litert-community/gemma-4-E4B-it-litert-lm",
            modelFile = "gemma-4-E4B-it.litertlm",
            sha256 = "0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0",
            description = "The larger Gemma 4. Same image, audio and thinking support as E2B with noticeably better answers, for devices with memory to spare.",
            sizeBytes = 3_659_530_240L,
            minDeviceMemoryGb = 12,
            tags = listOf("multimodal", "thinking", "tools"),
        ),
        LiteRtCatalogEntry(
            displayName = "Qwen2.5 1.5B Instruct",
            modelId = "litert-community/Qwen2.5-1.5B-Instruct",
            modelFile = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            sha256 = "c4a9b7289365ab80fe599b844b77ad253eb3c53fb0e5d963d699146a6f01255e",
            description = "Small, fast and dependable. Text only, 4K context, and the most reliable choice on devices where the Gemma vision encoder will not start.",
            sizeBytes = 1_597_922_856L,
            minDeviceMemoryGb = 6,
            recommended = true,
            tags = listOf("tools"),
        ),
        LiteRtCatalogEntry(
            displayName = "Qwen3 0.6B",
            modelId = "litert-community/Qwen3-0.6B",
            modelFile = "qwen3_0_6b_mixed_int4.litertlm",
            sha256 = "7900eb4e7362d88c58782c6f9999bb7a129e03544aa98b8f338ea0cc5d8c22c1",
            description = "Tiny but tool-capable, with an optional thinking mode. Runs comfortably on modest hardware.",
            sizeBytes = 497_516_544L,
            minDeviceMemoryGb = 4,
            recommended = true,
            tags = listOf("thinking", "tools"),
        ),
        LiteRtCatalogEntry(
            displayName = "Phi-4 mini Instruct",
            modelId = "litert-community/Phi-4-mini-instruct",
            modelFile = "Phi-4-mini-instruct_multi-prefill-seq_q8_ekv4096.litertlm",
            sha256 = "7764d4deb53800578307be33039476b38a6c370fff71bedb3c0552563e23ab02",
            description = "Microsoft's compact instruct model, strong at reasoning and code for its size. Text only, 4K context.",
            sizeBytes = 3_910_090_752L,
            minDeviceMemoryGb = 12,
            tags = listOf("tools"),
        ),
        LiteRtCatalogEntry(
            displayName = "Gemma 4 12B",
            modelId = "litert-community/gemma-4-12B-it-litert-lm",
            modelFile = "gemma-4-12B-it.litertlm",
            sha256 = "58fd31b778ca2c21c80d634fb34fc5a89d11d563a38dfd3cbf1b40dbf252a8b6",
            description = "Desktop-class Gemma 4. Far beyond what a phone can hold, listed for tablets and high-memory devices only.",
            sizeBytes = 6_883_278_368L,
            minDeviceMemoryGb = 16,
            tags = listOf("multimodal", "thinking", "tools"),
        ),
        LiteRtCatalogEntry(
            displayName = "Qwen3 4B",
            modelId = "litert-community/Qwen3-4B",
            modelFile = "qwen3_4b_mixed_int4.litertlm",
            sha256 = "569fe029f51e55b6377f98ebd7f6d26431bc73e1d632034f5389f2fd720da701",
            description = "The strongest text-only model here that still fits a phone. Thinking mode and solid tool use.",
            sizeBytes = 2_659_053_760L,
            minDeviceMemoryGb = 8,
            tags = listOf("thinking", "tools"),
        ),
        LiteRtCatalogEntry(
            displayName = "Qwen3 1.7B",
            modelId = "litert-community/Qwen3-1.7B",
            modelFile = "Qwen3_1.7B.litertlm",
            sha256 = "362ec1c906a49bbe1e68b118fdb789b70a713063b00ac914043cbda03bcf3d9a",
            description = "A middle-ground Qwen3: better answers than 0.6B, lighter than 4B.",
            sizeBytes = 2_056_729_520L,
            minDeviceMemoryGb = 6,
            tags = listOf("thinking", "tools"),
        ),
        LiteRtCatalogEntry(
            displayName = "SmolLM3 3B",
            modelId = "litert-community/SmolLM3-3B",
            modelFile = "SmolLM3-3B_q4_block32_ekv4096.litertlm",
            sha256 = "bdd7eb05b6764fb5a5173bdbdd59354a26f66e4c20b040f0d3da3532071d18f6",
            description = "HuggingFace's own 3B, built for reasoning and tool use, quantised to about 2GB.",
            sizeBytes = 2_004_633_520L,
            minDeviceMemoryGb = 6,
            tags = listOf("thinking", "tools"),
        ),
        LiteRtCatalogEntry(
            displayName = "Qwen3 0.6B (int4)",
            modelId = "litert-community/Qwen3-0.6B-int4",
            modelFile = "qwen3_0.6b_q4_block32_ekv1280.litertlm",
            sha256 = "312ce4e6bc0816edf844b9b7e66542648a89440b54822c3581e48a19e9ff5715",
            description = "The smallest model here at about 350MB. Short 1.3K context, but it runs almost anywhere.",
            sizeBytes = 347_251_840L,
            minDeviceMemoryGb = 3,
            tags = listOf("thinking", "tools"),
        ),
    )

    /** Find an entry by modelFile (matches what's stored in our provider config). Useful for
     *  rendering "you have <X> installed" in the UI. */
    fun findByModelFile(modelFile: String): LiteRtCatalogEntry? =
        ENTRIES.firstOrNull { it.modelFile == modelFile }

    /** The catalog's display name for [modelFile], falling back to the bare filename for a
     *  model the user installed from a pasted URL. Keeps the chat model picker readable
     *  instead of showing `Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.litertlm`. */
    fun displayNameFor(modelFile: String): String =
        findByModelFile(modelFile)?.displayName ?: modelFile.substringBeforeLast(".litertlm")
}
