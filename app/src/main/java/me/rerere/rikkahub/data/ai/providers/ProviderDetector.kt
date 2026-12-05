package me.rerere.rikkahub.data.ai.providers

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.uuid.Uuid

/** The three wire formats a server can speak. */
enum class ApiFormat { OPENAI, ANTHROPIC, GEMINI }

/**
 * A service the "Connect any provider" sheet can recognise: its official address and format,
 * and the built-in entry it fills (so a key for Groq completes the Groq row instead of adding a
 * second "Groq").
 */
data class KnownService(
    val name: String,
    val format: ApiFormat,
    val baseUrl: String,
    val builtInId: Uuid? = null,
)

/** Where to ask, in which formats, and the name and built-in row the result belongs to. */
data class ConnectPlan(
    val name: String,
    val bases: List<String>,
    val formats: List<ApiFormat>,
    val builtInId: Uuid? = null,
)

/**
 * Pure rules behind "paste a key or an address". A key is only ever matched by its documented
 * prefix; an ambiguous key (plain `sk-...`) is never tried against several vendors to find a
 * match - the owner picks the service, so a key only reaches the host it was issued for.
 */
object ProviderDetector {

    /** Documented key prefixes, most specific first (`sk-ant-` before the generic `sk-`). */
    private val KEY_PREFIXES: List<Pair<String, String>> = listOf(
        "sk-ant-" to "Anthropic",
        "sk-or-" to "OpenRouter",
        "sk-proj-" to "OpenAI",
        "sk-svcacct-" to "OpenAI",
        "gsk_" to "Groq",
        "xai-" to "xAI",
        "AIza" to "Gemini",
        "csk-" to "Cerebras",
        "nvapi-" to "NVIDIA NIM",
        "hf_" to "Hugging Face",
        "pplx-" to "Perplexity",
    )

    /** The service a key belongs to, by prefix; null when the prefix is not unique to one service. */
    fun serviceNameForKey(key: String): String? {
        val trimmed = key.trim()
        return KEY_PREFIXES.firstOrNull { (prefix, _) -> trimmed.startsWith(prefix) }?.second
    }

    /** Endpoint tails people paste along with the base address. */
    private val ENDPOINT_TAILS = listOf("/chat/completions", "/completions", "/messages", "/responses", "/models")

    /**
     * The base addresses worth trying for what was pasted: scheme added, endpoint tail and
     * trailing slashes removed, then the address as given and (when it has no version) with
     * `/v1`. Empty when the text is not an address.
     */
    fun candidateBaseUrls(input: String): List<String> {
        var text = input.trim()
        if (text.isEmpty() || text.any { it.isWhitespace() }) return emptyList()
        if (!text.startsWith("http://") && !text.startsWith("https://")) text = "https://$text"
        text = text.trimEnd('/')
        ENDPOINT_TAILS.firstOrNull { text.endsWith(it) }?.let { text = text.removeSuffix(it).trimEnd('/') }
        val url = text.toHttpUrlOrNull() ?: return emptyList()
        if (!url.host.contains('.') && url.host != "localhost") return emptyList()
        val hasVersion = Regex("/v\\d+[a-z]*(beta\\d*)?$").containsMatchIn(text)
        return if (hasVersion) listOf(text) else listOf(text, "$text/v1")
    }

    private val ADDRESS = Regex("^(https?://)?(localhost|\\d{1,3}(\\.\\d{1,3}){3}|([a-z0-9-]{1,63}\\.)+[a-z]{2,24})(:\\d+)?(/\\S*)?$", RegexOption.IGNORE_CASE)

    /**
     * True when the pasted text is a server address rather than a key: localhost, an IPv4
     * address or a host ending in a letters-only TLD (a dotted token like a JWT does not pass).
     */
    fun looksLikeAddress(text: String): Boolean {
        val trimmed = text.trim()
        if (!ADDRESS.matches(trimmed)) return false
        // A label of 24+ hex characters is a key id (Zhipu: <32 hex>.<16 chars>), not a host;
        // "probing" it would send the key to the DNS resolver.
        if (!trimmed.contains("://")) {
            val host = trimmed.substringBefore('/').substringBefore(':')
            if (host.split('.').any { it.length >= 24 && it.all { c -> c.isDigit() || c.lowercaseChar() in 'a'..'f' } }) return false
        }
        return true
    }

    /** A known service is asked only at its official address, only in its own format. */
    fun planFor(service: KnownService): ConnectPlan =
        ConnectPlan(service.name, candidateBaseUrls(service.baseUrl), listOf(service.format), service.builtInId)

    /**
     * A pasted address is asked only on its own host. A catalogued host also gets its official
     * path tried (people paste `api.groq.com` for `api.groq.com/openai/v1`) and fills its built-in
     * row; any other host is tried in all three formats. Null when the text is not an address.
     */
    fun planForAddress(address: String, services: List<KnownService>): ConnectPlan? {
        val bases = candidateBaseUrls(address).ifEmpty { return null }
        val host = hostOf(bases.first()) ?: return null
        val known = serviceForAddress(bases.first(), services)
            ?: return ConnectPlan(nameForHost(host), bases, ApiFormat.entries.toList())
        return ConnectPlan(known.name, (bases + candidateBaseUrls(known.baseUrl)).distinct(), listOf(known.format), known.builtInId)
    }

    /**
     * The row to save. A built-in keeps its own address and options and gains the key and the
     * models it does not list yet; anything else is the probed entry, enabled, with [models].
     */
    fun entryToSave(probed: ProviderSetting, builtIn: ProviderSetting?, key: String, models: List<Model>): ProviderSetting {
        val known = builtIn?.models.orEmpty()
        val merged = known + models.filter { model -> known.none { it.modelId == model.modelId } }
        return when (builtIn) {
            is ProviderSetting.OpenAI -> builtIn.copy(apiKey = key.trim(), enabled = true, models = merged)
            is ProviderSetting.Claude -> builtIn.copy(apiKey = key.trim(), enabled = true, models = merged)
            is ProviderSetting.Google -> builtIn.copy(apiKey = key.trim(), enabled = true, models = merged)
            else -> probed.copyProvider(enabled = true, models = models)
        }
    }

    /** Host of an address, without `www.`; null when it is not an address. */
    fun hostOf(url: String): String? = url.toHttpUrlOrNull()?.host?.removePrefix("www.")

    /**
     * The known service a pasted [address] belongs to. The only service on its host matches
     * whatever the path (people paste a bare host). When several share the host (OpenCode Zen and
     * Go on opencode.ai), the one whose path the address starts with wins, the longest first;
     * none of them means a row of its own. It used to take the first service on the host, so a
     * Go key filled the Zen row.
     */
    fun serviceForAddress(address: String, services: List<KnownService>): KnownService? {
        val url = address.toHttpUrlOrNull() ?: return null
        val host = url.host.removePrefix("www.")
        val onHost = services.filter { hostOf(it.baseUrl) == host }
        if (onHost.size <= 1) return onHost.firstOrNull()
        val path = url.encodedPath.trimEnd('/')
        return onHost
            .map { it to (it.baseUrl.toHttpUrlOrNull()?.encodedPath?.trimEnd('/') ?: "") }
            .filter { (_, servicePath) -> path == servicePath || path.startsWith("$servicePath/") }
            .maxByOrNull { (_, servicePath) -> servicePath.length }
            ?.first
    }

    /** The wire format a saved provider speaks. */
    fun formatOf(provider: ProviderSetting): ApiFormat? = when (provider) {
        is ProviderSetting.OpenAI -> ApiFormat.OPENAI
        is ProviderSetting.Claude -> ApiFormat.ANTHROPIC
        is ProviderSetting.Google -> ApiFormat.GEMINI
        else -> null
    }

    /** Known services built from the shipped providers that speak one of the three formats. */
    fun servicesFrom(defaults: List<ProviderSetting>): List<KnownService> = defaults.mapNotNull { provider ->
        val format = formatOf(provider) ?: return@mapNotNull null
        val baseUrl = when (provider) {
            is ProviderSetting.OpenAI -> provider.baseUrl
            is ProviderSetting.Claude -> provider.baseUrl
            is ProviderSetting.Google -> provider.baseUrl
            else -> return@mapNotNull null
        }
        KnownService(name = provider.name, format = format, baseUrl = baseUrl, builtInId = provider.id)
    }

    /** A provider entry of [format] at [baseUrl] with [key], ready for its models to be listed. */
    fun providerFor(format: ApiFormat, name: String, baseUrl: String, key: String, id: Uuid = Uuid.random()): ProviderSetting =
        when (format) {
            ApiFormat.OPENAI -> ProviderSetting.OpenAI(id = id, name = name, baseUrl = baseUrl, apiKey = key.trim())
            ApiFormat.ANTHROPIC -> ProviderSetting.Claude(id = id, name = name, baseUrl = baseUrl, apiKey = key.trim())
            ApiFormat.GEMINI -> ProviderSetting.Google(id = id, name = name, baseUrl = baseUrl, apiKey = key.trim())
        }

    /** A readable name for a server nobody catalogued: its host without `api.` and the TLD. */
    fun nameForHost(host: String): String {
        val parts = host.removePrefix("api.").split('.')
        val core = if (parts.size >= 2) parts[parts.size - 2] else parts.first()
        return core.replaceFirstChar { it.uppercase() }
    }
}
