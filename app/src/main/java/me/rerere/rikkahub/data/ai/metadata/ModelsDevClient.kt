package me.rerere.rikkahub.data.ai.metadata

import kotlinx.serialization.json.booleanOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.BuildConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Fetches https://models.dev/api.json and projects it to the provider sections the app
 * actually has configured. The full document is ~7 MB; only entries under the requested
 * provider keys are kept, so the cache stays small.
 *
 * No credentials are involved; the endpoint is a public registry. A browser-ish
 * User-Agent is sent because default/empty UAs are blocked by some CDN frontends.
 */
fun interface ModelMetadataSource {
    suspend fun fetch(providerKeys: Set<String>): Map<String, ModelMetadata>
}

class ModelsDevClient(
    private val httpClient: OkHttpClient = defaultClient(),
    private val json: Json = Json { ignoreUnknownKeys = true },
) : ModelMetadataSource {
    override suspend fun fetch(providerKeys: Set<String>): Map<String, ModelMetadata> = withContext(Dispatchers.IO) {
        require(providerKeys.isNotEmpty()) { "No provider keys to fetch" }
        val request = Request.Builder()
            .url(API_URL)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        httpClient.newCall(request).execute().use { response ->
            require(response.isSuccessful) { "models.dev returned HTTP ${response.code}" }
            // Capped read: the api.json is a multi-MB document and
            // an unbounded .string() would buffer whatever the endpoint returns. It was 6.8 MB in
            // 2026-11 and grows every week: the 8 MB chat cap would have cut it and every refresh
            // after that would have failed to parse.
            val body = me.rerere.ai.util.HttpBodyLimit.readWithinOrNull(response, MAX_BODY_BYTES)
                ?: error("models.dev api.json is larger than ${MAX_BODY_BYTES / (1024 * 1024)} MB")
            require(body.isNotBlank()) { "models.dev returned an empty body" }
            project(json.parseToJsonElement(body), providerKeys)
        }
    }

    companion object {
        const val API_URL = "https://models.dev/api.json"

        /** The api.json read limit: room for years of growth, still a bounded read. */
        const val MAX_BODY_BYTES = 32L * 1024 * 1024
        // Derived from the build so the outbound UA cannot drift from
        // the release the docs quote (was hardcoded "2.5").
        val USER_AGENT = "AxonAgent/${BuildConfig.VERSION_NAME}"

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        /**
         * Keeps only entries under [providerKeys]; missing/odd shapes are skipped rather
         * than failing - the whole feature is enrichment, never a hard dependency.
         */
        fun project(root: JsonElement, providerKeys: Set<String>): Map<String, ModelMetadata> {
            val rootObject = root as? JsonObject ?: return emptyMap()
            val out = LinkedHashMap<String, ModelMetadata>()
            for (providerKey in providerKeys) {
                val section = rootObject[providerKey] as? JsonObject ?: continue
                val models = section["models"] as? JsonObject ?: continue
                for ((modelId, entry) in models) {
                    val obj = entry as? JsonObject ?: continue
                    val limit = obj["limit"] as? JsonObject
                    val cost = obj["cost"] as? JsonObject
                    out["$providerKey/$modelId"] = ModelMetadata(
                        id = modelId,
                        name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        contextLength = limit?.get("context")?.jsonPrimitive?.intOrNull,
                        maxOutputTokens = limit?.get("output")?.jsonPrimitive?.intOrNull,
                        inputPricePerMTok = cost?.get("input")?.jsonPrimitive?.doubleOrNull,
                        outputPricePerMTok = cost?.get("output")?.jsonPrimitive?.doubleOrNull,
                        cachedReadPricePerMTok = cost?.get("cache_read")?.jsonPrimitive?.doubleOrNull,
                        cacheWritePricePerMTok = cost?.get("cache_write")?.jsonPrimitive?.doubleOrNull,
                        releaseDate = obj["release_date"]?.jsonPrimitive?.contentOrNull,
                        supportsTools = obj["tool_call"]?.jsonPrimitive?.booleanOrNull,
                        supportsReasoning = obj["reasoning"]?.jsonPrimitive?.booleanOrNull,
                        supportsAttachment = obj["attachment"]?.jsonPrimitive?.booleanOrNull,
                    )
                }
            }
            return out
        }
    }
}
