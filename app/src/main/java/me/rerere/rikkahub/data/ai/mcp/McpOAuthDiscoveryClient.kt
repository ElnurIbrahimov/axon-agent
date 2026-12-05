package me.rerere.rikkahub.data.ai.mcp

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.ai.mcp.control.McpEndpointPolicy
import me.rerere.rikkahub.utils.readCappedUtf8
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "McpOAuthDiscovery"

// Metadata documents are small; capping the read keeps an oversized or
// hostile response from OOM-ing the app during discovery. Error bodies only feed a short
// diagnostic snippet, so they get a tighter bound.
private const val MAX_METADATA_BYTES = 512L * 1024
private const val MAX_ERROR_BODY_BYTES = 64L * 1024

// Metadata GETs may follow redirects only within the same origin; hops
// beyond this cap are refused (each hop is re-checked in executeRaw).
private const val MAX_REDIRECT_HOPS = 3

/** MCP 授权规范特有的资源服务器与授权服务器元数据发现。 */
internal class McpOAuthDiscoveryClient(
    httpClient: OkHttpClient,
) {
    // Discovery GETs may redirect only within the same origin; that hop
    // policy lives in executeRaw below, so the transport must not auto-follow.
    private val httpClient: OkHttpClient = httpClient.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    @Serializable
    data class ProtectedResourceMetadata(
        val resource: String? = null,
        @SerialName("authorization_servers") val authorizationServers: List<String> = emptyList(),
        @SerialName("scopes_supported") val scopesSupported: List<String>? = null,
    )

    @Serializable
    data class AuthorizationServerMetadata(
        val issuer: String? = null,
        @SerialName("authorization_endpoint") val authorizationEndpoint: String? = null,
        @SerialName("token_endpoint") val tokenEndpoint: String? = null,
        @SerialName("registration_endpoint") val registrationEndpoint: String? = null,
        @SerialName("scopes_supported") val scopesSupported: List<String>? = null,
        @SerialName("code_challenge_methods_supported") val codeChallengeMethodsSupported: List<String>? = null,
    )

    /**
     * 优先根据 MCP Server 401 响应中的 resource_metadata 定位，退回 RFC 9728
     * well-known 路径。
     */
    suspend fun discoverProtectedResource(serverUrl: String): ProtectedResourceMetadata =
        withContext(Dispatchers.IO) {
            val candidates = buildList {
                probeResourceMetadataUrl(serverUrl)?.let { add(it) }
                addAll(wellKnownProtectedResourceUrls(serverUrl))
            }.distinct().filter { url ->
                val rejection = McpEndpointPolicy.validateEndpoint(url, serverUrl)
                if (rejection != null) {
                    Log.w(TAG, "Refusing protected-resource candidate ($rejection): $url")
                }
                rejection == null
            }
            for (url in candidates) {
                val metadata = runCatching { getJson<ProtectedResourceMetadata>(url) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
                if (metadata != null && metadata.authorizationServers.isNotEmpty()) {
                    Log.i(TAG, "Protected resource metadata: $url -> ${metadata.authorizationServers}")
                    return@withContext metadata
                }
            }
            error("Could not find the server's OAuth protected resource metadata")
        }

    /**
     * 依次尝试 RFC 8414 与 OIDC Discovery 的 well-known 路径。按 L05-01 对每个候选端点做
     * 端点策略校验（serverUrl 为已配置的服务器 URL，即信任来源）。
     */
    suspend fun discoverAuthorizationServer(
        issuer: String,
        serverUrl: String,
    ): AuthorizationServerMetadata =
        withContext(Dispatchers.IO) {
            val candidates = wellKnownAuthorizationServerUrls(issuer).filter { url ->
                val rejection = McpEndpointPolicy.validateEndpoint(url, serverUrl)
                if (rejection != null) {
                    Log.w(TAG, "Refusing authorization-server candidate ($rejection): $url")
                }
                rejection == null
            }
            if (candidates.isEmpty()) {
                error("Every authorization server metadata address was rejected: $issuer")
            }
            for (url in candidates) {
                val metadata = runCatching { getJson<AuthorizationServerMetadata>(url) }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
                if (metadata?.authorizationEndpoint != null && metadata.tokenEndpoint != null) {
                    Log.i(TAG, "Authorization server metadata: $url")
                    return@withContext metadata
                }
            }
            error("Could not find the authorization server's metadata: $issuer")
        }

    private suspend fun probeResourceMetadataUrl(serverUrl: String): String? {
        val request = Request.Builder()
            .url(serverUrl)
            .header("Accept", "application/json, text/event-stream")
            .get()
            .build()
        return runCatching {
            executeRaw(request).use { response ->
                if (response.code != 401) return null
                val header = response.header("WWW-Authenticate") ?: return null
                RESOURCE_METADATA_REGEX.find(header)?.groupValues?.getOrNull(1)
            }
        }.getOrNull()
    }

    private fun wellKnownProtectedResourceUrls(serverUrl: String): List<String> {
        val url = serverUrl.toHttpUrlOrNull() ?: return emptyList()
        val origin = "${url.scheme}://${url.host}${portSuffix(url)}"
        val path = url.encodedPath.trimEnd('/')
        return buildList {
            if (path.isNotEmpty() && path != "/") {
                add("$origin/.well-known/oauth-protected-resource$path")
            }
            add("$origin/.well-known/oauth-protected-resource")
        }.distinct()
    }

    private fun wellKnownAuthorizationServerUrls(issuer: String): List<String> {
        val url = issuer.toHttpUrlOrNull() ?: return emptyList()
        val origin = "${url.scheme}://${url.host}${portSuffix(url)}"
        val path = url.encodedPath.trimEnd('/')
        return buildList {
            if (path.isNotEmpty() && path != "/") {
                add("$origin/.well-known/oauth-authorization-server$path")
                add("$origin/.well-known/openid-configuration$path")
                add("$origin$path/.well-known/openid-configuration")
            }
            add("$origin/.well-known/oauth-authorization-server")
            add("$origin/.well-known/openid-configuration")
        }.distinct()
    }

    private fun portSuffix(url: HttpUrl): String {
        val defaultPort = HttpUrl.defaultPort(url.scheme)
        return if (url.port == defaultPort) "" else ":${url.port}"
    }

    private suspend inline fun <reified T> getJson(url: String): T {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()
        val text = execute(request)
        return json.decodeFromString(text)
    }

    private suspend fun execute(request: Request): String {
        executeRaw(request).use { response ->
            if (!response.isSuccessful) {
                val snippet = runCatching { response.body.readCappedUtf8(MAX_ERROR_BODY_BYTES) }
                    .getOrDefault("")
                throw IOException("HTTP ${response.code} for ${request.url}: ${snippet.take(300)}")
            }
            return response.body.readCappedUtf8(MAX_METADATA_BYTES)
        }
    }

    private suspend fun executeRaw(request: Request): Response {
        var current = request
        var hops = 0
        while (true) {
            val response = rawCall(current)
            when (val decision = McpRedirectPolicy.decide(
                current = current.url,
                code = response.code,
                location = response.header("Location"),
                hops = hops,
                maxHops = MAX_REDIRECT_HOPS,
            )) {
                is McpRedirectPolicy.Decision.NotARedirect -> return response
                is McpRedirectPolicy.Decision.Refuse -> {
                    response.close()
                    throw IOException("refusing redirect (${current.url}): ${decision.reason}")
                }
                is McpRedirectPolicy.Decision.Follow -> {
                    response.close()
                    current = current.newBuilder().url(decision.target).build()
                    hops++
                }
            }
        }
    }

    private suspend fun rawCall(request: Request): Response =
        suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (continuation.isActive) continuation.resume(response) else response.close()
                }
            })
        }

    companion object {
        private val RESOURCE_METADATA_REGEX = Regex("resource_metadata=\"([^\"]+)\"")

        /** RFC 8707 与 MCP 规范使用的 canonical resource URI。 */
        fun canonicalResource(serverUrl: String): String {
            val url = serverUrl.toHttpUrlOrNull() ?: return serverUrl
            return url.newBuilder().fragment(null).build().toString()
        }
    }
}
