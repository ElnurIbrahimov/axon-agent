package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting
import kotlin.uuid.Uuid

/** Id of the retired built-in upstream provider ("RikkaHub", api.rikka-ai.com). */
internal val LEGACY_UPSTREAM_PROVIDER_ID: Uuid = Uuid.parse("a8d2d463-e8c0-41f2-b89e-f5eb8e716cce")

/**
 * One-time: switch deferred tool loading on for every existing assistant. Every message used to
 * ship every tool schema (about 35K tokens before the first word); the core set plus tool_search
 * keeps the rest a call away. Once the flag is set, the owner's per-assistant choice is respected.
 */
internal fun Settings.withLeanContext(): Settings =
    if (leanContextApplied) {
        this
    } else {
        copy(
            assistants = assistants.map { it.copy(toolSearchEnabled = true) },
            leanContextApplied = true,
        )
    }

/**
 * The Chinese inference and reseller platforms that used to ship as built-ins (model makers
 * such as DeepSeek, Moonshot, Zhipu, StepFun, Hunyuan, MiniMax and MiMo stay).
 */
internal val RETIRED_INFERENCE_PROVIDER_IDS: Set<Uuid> = setOf(
    Uuid.parse("1b1395ed-b702-4aeb-8bc1-b681c4456953"), // AiHubMix
    Uuid.parse("2a05506f-3a59-450a-a493-33a82bc85a81"), // APIMart
    Uuid.parse("56a94d29-c88b-41c5-8e09-38a7612d6cf8"), // SiliconFlow
    Uuid.parse("da020a90-f7b3-4c29-b90e-c511a0630630"), // TokenPony
    Uuid.parse("f76cae46-069a-4334-ab8e-224e4979e58c"), // Aliyun Bailian
    Uuid.parse("3dfd6f9b-f9d9-417f-80c1-ff8d77184191"), // Volcengine
    Uuid.parse("da93779f-3956-48cc-82ef-67bb482eaaf7"), // 302.AI
    Uuid.parse("aecf04fd-cb5c-4582-aed2-e8bf393923fd"), // Sui-xiang gateway
    Uuid.parse("afbc54ad-807e-4455-9594-7d7a546356ad"), // MaruCode
    Uuid.parse("53027b08-1b58-43d5-90ed-29173203e3d8"), // AckAI
    Uuid.parse("4da09554-8844-4cc8-a4a9-fe1b2515e91b"), // UnifyLLM
)

/**
 * One-time: drop the retired built-in upstream provider, and every retired inference platform
 * that holds no API key, from the saved provider list. One with a key is the owner's own setup
 * and is left alone.
 */
internal fun Settings.withoutLegacyUpstreamProvider(): Settings =
    if (legacyProviderRemoved) {
        this
    } else {
        copy(
            providers = providers.filterNot { provider ->
                provider.id == LEGACY_UPSTREAM_PROVIDER_ID ||
                    (provider.id in RETIRED_INFERENCE_PROVIDER_IDS && !provider.hasApiKey())
            },
            legacyProviderRemoved = true,
        )
    }

/** Built-in model makers that shipped with Chinese display names, and their English names. */
internal val ENGLISH_PROVIDER_NAMES: Map<Uuid, Pair<String, String>> = mapOf(
    Uuid.parse("d6c4d8c6-3f62-4ca9-a6f3-7ade6b15ecc3") to ("月之暗面" to "Kimi (Moonshot)"),
    Uuid.parse("3bc40dc1-b11a-46fa-863b-6306971223be") to ("智谱AI开放平台" to "GLM (Zhipu)"),
    Uuid.parse("f4f8870e-82d3-495b-9b64-d58e508b3b2c") to ("阶跃星辰" to "StepFun"),
    Uuid.parse("ef5d149b-8e34-404b-818c-6ec242e5c3c5") to ("腾讯Hunyuan" to "Hunyuan (Tencent)"),
)

/**
 * One-time provider tidy-up:
 *  - a saved copy still carrying a built-in's old Chinese name gets its English name (a name
 *    the owner typed himself is left alone);
 *  - two MiniMax entries (the built-in plus one added by hand) showed as two identical rows.
 *    Keep the ones that hold a key; when none does, keep the built-in. A dropped built-in is
 *    recorded as deleted, or the start-up re-seed puts it straight back.
 */
internal fun Settings.withTidyProviders(): Settings {
    if (providersTidied) return this
    val renamed = providers.map { provider ->
        val (old, new) = ENGLISH_PROVIDER_NAMES[provider.id] ?: return@map provider
        if (provider.name == old) provider.copyProvider(name = new) else provider
    }
    val miniMax = renamed.filter { it.isMiniMax() }
    if (miniMax.size < 2) return copy(providers = renamed, providersTidied = true)
    // By id: `builtIn` is not stored, so a saved copy only says what DEFAULT_PROVIDERS says.
    val builtInIds = DEFAULT_PROVIDERS.map { it.id }.toSet()
    val keyed = miniMax.filter { it.hasApiKey() }
    val keep = keyed.ifEmpty { listOf(miniMax.firstOrNull { it.id in builtInIds } ?: miniMax.first()) }.map { it.id }.toSet()
    val dropped = miniMax.filter { it.id !in keep }
    return copy(
        providers = renamed.filterNot { it in dropped },
        deletedBuiltInProviderIds = deletedBuiltInProviderIds + dropped.map { it.id }.filter { it in builtInIds },
        providersTidied = true,
    )
}

private fun ProviderSetting.isMiniMax(): Boolean = when (this) {
    is ProviderSetting.OpenAI -> baseUrl.contains("minimax", ignoreCase = true)
    is ProviderSetting.Claude -> baseUrl.contains("minimax", ignoreCase = true)
    else -> false
} || name.trim().equals("MiniMax", ignoreCase = true)

private fun ProviderSetting.hasApiKey(): Boolean = when (this) {
    is ProviderSetting.OpenAI -> apiKey.isNotBlank()
    is ProviderSetting.Claude -> apiKey.isNotBlank()
    is ProviderSetting.Google -> apiKey.isNotBlank()
    else -> true
}
