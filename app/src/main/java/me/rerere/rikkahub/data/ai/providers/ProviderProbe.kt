package me.rerere.rikkahub.data.ai.providers

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.awaitCredentialSafe
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.uuid.Uuid

/**
 * Asks a server which of the three formats it speaks, with the owner's key, at exactly the
 * addresses [ProviderDetector] produced from what he pasted (or a known service's official
 * address). Redirects to another host drop the key ([awaitCredentialSafe]).
 */
class ProviderProbe(
    private val client: OkHttpClient,
    private val providerManager: ProviderManager,
) {
    sealed interface Result {
        /**
         * The server listed its models with this key; [provider] is ready to save. [keyVerified] is
         * false when the server lists them without any key too, so the key itself was not checked;
         * [modelsError] says why the model list could not be read, when it could not.
         */
        data class Connected(
            val provider: ProviderSetting,
            val models: List<Model>,
            val keyVerified: Boolean = true,
            val modelsError: String? = null,
        ) : Result

        /** Something answered in [format] at [baseUrl] but refused the key. */
        data class KeyRejected(val baseUrl: String, val format: ApiFormat) : Result

        /** Nothing at these addresses speaks an AI API (every probe was a 404 or similar). */
        data object NothingThere : Result

        /** The server could not be reached at all. */
        data class Unreachable(val message: String) : Result
    }

    suspend fun probe(
        name: String,
        bases: List<String>,
        key: String,
        formats: List<ApiFormat>,
        id: Uuid = Uuid.random(),
    ): Result {
        var rejected: Result.KeyRejected? = null
        var unreachable: String? = null
        for (base in bases) {
            for (format in formats) {
                val (code, body) = try {
                    status(base, key.trim(), format)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    unreachable = e.message ?: e::class.simpleName
                    continue
                }
                when (classify(code, body)) {
                    ProbeOutcome.OK -> {
                        val keyCheck = checkKey(base, key.trim(), format)
                        if (keyCheck == KeyCheck.REFUSED) {
                            if (rejected == null) rejected = Result.KeyRejected(base, format)
                            continue
                        }
                        val provider = ProviderDetector.providerFor(format, name, base, key, id)
                        var modelsError: String? = null
                        val models = try {
                            providerManager.getProviderByType(provider).listModels(provider)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            modelsError = e.message ?: e::class.simpleName
                            emptyList()
                        }
                        return Result.Connected(provider, models, keyVerified = keyCheck == KeyCheck.VERIFIED, modelsError = modelsError)
                    }
                    ProbeOutcome.KEY_REFUSED -> if (rejected == null) rejected = Result.KeyRejected(base, format)
                    ProbeOutcome.ABSENT -> Unit
                }
            }
        }
        return rejected ?: unreachable?.let { Result.Unreachable(it) } ?: Result.NothingThere
    }

    private enum class KeyCheck { VERIFIED, UNVERIFIED, REFUSED }

    /**
     * Whether the server really checked [key]. Many servers list their models without any key, so
     * a 200 model list proved nothing and a wrong key showed as connected. OpenRouter has an
     * endpoint for the key itself; elsewhere the list is asked again without a key, and a refusal
     * then means the key was what let the first request in.
     */
    private suspend fun checkKey(base: String, key: String, format: ApiFormat): KeyCheck {
        if (key.isEmpty()) return KeyCheck.VERIFIED
        return try {
            if (ProviderDetector.hostOf(base) == "openrouter.ai") {
                val code = withContext(Dispatchers.IO) {
                    client.awaitCredentialSafe(
                        Request.Builder().url("$base/key").get().header("Authorization", "Bearer $key").build(),
                    ).use { it.code }
                }
                when (code) {
                    in 200..299 -> KeyCheck.VERIFIED
                    401, 403 -> KeyCheck.REFUSED
                    else -> KeyCheck.UNVERIFIED
                }
            } else {
                val (code, body) = status(base, "", format)
                if (classify(code, body) == ProbeOutcome.OK) KeyCheck.UNVERIFIED else KeyCheck.VERIFIED
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("ProviderProbe", "key check failed", e)
            KeyCheck.UNVERIFIED
        }
    }

    private suspend fun status(base: String, key: String, format: ApiFormat): Pair<Int, String> = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url("$base/models").get()
        // A local server (Ollama, LM Studio) takes no key; send no credential header at all then.
        if (key.isNotEmpty()) when (format) {
            ApiFormat.OPENAI -> builder.header("Authorization", "Bearer $key")
            ApiFormat.ANTHROPIC -> builder.header("x-api-key", key)
            ApiFormat.GEMINI -> builder.header("x-goog-api-key", key)
        }
        if (format == ApiFormat.ANTHROPIC) builder.header("anthropic-version", "2023-06-01")
        client.awaitCredentialSafe(builder.build()).use { response ->
            response.code to if (response.isSuccessful) response.body.string() else ""
        }
    }
}

internal enum class ProbeOutcome { OK, KEY_REFUSED, ABSENT }

/**
 * 2xx with a JSON model list: the format and key work. 401/403: right place, the key was
 * refused. Anything else, including a web page that answers 200 on every path: not here.
 */
internal fun classify(code: Int, body: String): ProbeOutcome = when (code) {
    in 200..299 -> if (isModelList(body)) ProbeOutcome.OK else ProbeOutcome.ABSENT
    401, 403 -> ProbeOutcome.KEY_REFUSED
    else -> ProbeOutcome.ABSENT
}

/** All three formats answer `/models` with a JSON object holding `data` or `models`. */
internal fun isModelList(body: String): Boolean =
    body.trimStart().startsWith("{") && ("\"data\"" in body || "\"models\"" in body)
