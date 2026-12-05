package me.rerere.rikkahub.data.ai.metadata

/**
 * Maps an app-side provider display name (e.g. "DeepSeek", "Google Gemini", "OpenRouter")
 * onto models.dev's provider section keys. Keyword containment, most-specific first; a
 * provider may resolve to several candidate keys and the matcher tries them in order.
 * Keys verified against https://models.dev/api.json (225 providers).
 */
object ModelsDevProviderMap {
    private val RULES: List<Pair<String, List<String>>> = listOf(
        "deepseek" to listOf("deepseek"),
        "openai" to listOf("openai"),
        "chatgpt" to listOf("openai"),
        "codex" to listOf("openai"),
        "anthropic" to listOf("anthropic"),
        "claude" to listOf("anthropic"),
        "google" to listOf("google", "google-vertex"),
        "gemini" to listOf("google", "google-vertex"),
        "vertex" to listOf("google-vertex", "google"),
        "openrouter" to listOf("openrouter"),
        "groq" to listOf("groq"),
        "cerebras" to listOf("cerebras"),
        "mistral" to listOf("mistral"),
        "xai" to listOf("xai"),
        "grok" to listOf("xai"),
        "together" to listOf("togetherai"),
        "nvidia" to listOf("nvidia"),
        "moonshot" to listOf("moonshotai", "moonshotai-cn"),
        "kimi" to listOf("moonshotai"),
        "minimax" to listOf("minimax", "minimax-cn"),
        "alibaba" to listOf("alibaba", "alibaba-cn"),
        "qwen" to listOf("alibaba", "alibaba-cn"),
        "dashscope" to listOf("alibaba"),
        "siliconflow" to listOf("siliconflow", "siliconflow-cn"),
        "zhipu" to listOf("zhipuai", "zai"),
        "glm" to listOf("zai"),
        "zai" to listOf("zai"),
        "ollama" to listOf("ollama-cloud"),
        "poe" to listOf("poe"),
        "perplexity" to listOf("perplexity"),
        "copilot" to listOf("github-copilot"),
        // Seeded providers that mapped to nothing (keys checked in api.json, 2026-11-22). Go and
        // Zen price the same model differently, so neither falls back to the other.
        "opencode zen" to listOf("opencode"),
        "opencode go" to listOf("opencode-go"),
        "mimo" to listOf("xiaomi"),
        "xiaomi" to listOf("xiaomi"),
        "fireworks" to listOf("fireworks-ai"),
        "deepinfra" to listOf("deepinfra"),
        "hugging face" to listOf("huggingface"),
        "huggingface" to listOf("huggingface"),
        "vercel" to listOf("vercel"),
        "stepfun" to listOf("stepfun"),
        "cohere" to listOf("cohere"),
        "sambanova" to listOf("sambanova"),
        "nebius" to listOf("nebius"),
    )

    /**
     * Built-in providers whose DISPLAY name carries no ASCII
     * keyword (月之暗面, 阿里云百炼, 硅基流动, 智谱AI开放平台, ...) could never match the
     * rules above, so their models silently lost context/cost metadata (and PERCENT
     * auto-compaction became inert). Map the CN names explicitly.
     */
    private val NAME_ALIASES: List<Pair<String, List<String>>> = listOf(
        "月之暗面" to listOf("moonshotai", "moonshotai-cn"),
        "阿里云百炼" to listOf("alibaba", "alibaba-cn"),
        "硅基流动" to listOf("siliconflow", "siliconflow-cn"),
        "智谱AI开放平台" to listOf("zhipuai", "zai"),
    )

    fun keysFor(providerName: String): List<String> {
        NAME_ALIASES.firstOrNull { providerName.contains(it.first) }?.let { return it.second }
        val lower = providerName.lowercase()
        val out = LinkedHashSet<String>()
        for ((keyword, keys) in RULES) {
            if (keyword in lower) out += keys
        }
        return out.toList()
    }

    fun keysForProviders(providerNames: List<String>): Set<String> =
        providerNames.flatMap(::keysFor).toSet()
}
