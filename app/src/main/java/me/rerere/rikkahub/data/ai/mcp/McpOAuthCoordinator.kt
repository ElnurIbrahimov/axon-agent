package me.rerere.rikkahub.data.ai.mcp

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.oauth.OAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.mcp.control.McpEndpointPolicy
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private const val TAG = "McpOAuthCoordinator"
private const val TOKEN_REFRESH_LEEWAY_MS = 60_000L
internal const val MCP_OAUTH_CALLBACK_PORT = 52_134
internal const val MCP_OAUTH_CALLBACK_PATH = "/oauth/callback"
internal const val MCP_OAUTH_REDIRECT_URI =
    "http://127.0.0.1:$MCP_OAUTH_CALLBACK_PORT$MCP_OAUTH_CALLBACK_PATH"
private val OAUTH_CALLBACK_TIMEOUT = 5.minutes

/**
 * P5: a token refresh and the write of what it returned, as one step Stop cannot split. OAuth 2.1
 * rotates a public client's refresh token the moment the server answers; a cancel landing
 * between that answer and the write lost the new token, and the next refresh sent the old one
 * and the server flipped to "Needs authorization". (Codex and Grok refresh the same way.)
 */
internal suspend fun <T> refreshThenPersist(refresh: suspend () -> T, persist: suspend (T) -> Unit): T =
    withContext(NonCancellable) { refresh().also { persist(it) } }

/**
 * 负责 MCP OAuth 的授权、令牌刷新与持久化。
 *
 * 连接生命周期由配置流的消费者管理；令牌持久化后，配置变化会自然触发连接替换。
 */
internal class McpOAuthCoordinator(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val oauthClient: OAuthHttpClient,
    private val discoveryClient: McpOAuthDiscoveryClient,
    private val callbackServer: OAuthLoopbackCallbackServer,
    private val authorizationLauncher: OAuthAuthorizationLauncher,
    private val updateStatus: (Uuid, McpStatus) -> Unit,
) {
    private val authorizationJobs = ConcurrentHashMap<Uuid, Job>()
    private val refreshLocks = ConcurrentHashMap<Uuid, Mutex>()

    fun startAuthorization(config: McpServerConfig, context: Context) {
        authorizationJobs.remove(config.id)?.cancel()
        val job = appScope.launch {
            updateStatus(config.id, McpStatus.Authorizing)
            try {
                authorize(config, context.applicationContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "OAuth authorization failed for ${config.commonOptions.name}", e)
                updateStatus(config.id, McpStatus.Error.from(e, fallbackMessage = "OAuth authorization failed"))
            }
        }
        authorizationJobs[config.id] = job
        job.invokeOnCompletion { authorizationJobs.remove(config.id, job) }
    }

    fun cancelAuthorization(configId: Uuid) {
        authorizationJobs.remove(configId)?.cancel()
        updateStatus(configId, McpStatus.NeedsAuthorization)
    }

    fun forget(configId: Uuid) {
        authorizationJobs.remove(configId)?.cancel()
        refreshLocks.remove(configId)
    }

    suspend fun clearAuthorization(config: McpServerConfig): McpServerConfig {
        persistOAuthState(config.id, null)
        return settingsStore.settingsFlow.value.mcpServers.find { it.id == config.id }
            ?: config.clone(commonOptions = config.commonOptions.copy(oauth = null))
    }

    /**
     * 按 serverId 串行刷新。获得锁后重新读取配置，避免并发工具调用重复使用同一个 refresh token。
     */
    suspend fun ensureFreshToken(
        configInput: McpServerConfig,
        /** An access token the server just rejected with a 401: refresh it even if it looks fresh. */
        rejectedAccessToken: String? = null,
    ): McpServerConfig {
        val lock = refreshLocks.computeIfAbsent(configInput.id) { Mutex() }
        return lock.withLock {
            val config = settingsStore.settingsFlow.value.mcpServers.find { it.id == configInput.id }
                ?: configInput
            val oauth = config.commonOptions.oauth ?: return@withLock config
            if (!oauth.enabled || oauth.refreshToken.isNullOrBlank()) return@withLock config

            val expired = oauth.expiresAt > 0 &&
                System.currentTimeMillis() >= oauth.expiresAt - TOKEN_REFRESH_LEEWAY_MS
            // A rejected token is refreshed only if it is still the stored one: a concurrent call
            // that already refreshed it has left a newer token, which is used as is.
            val rejected = rejectedAccessToken != null && oauth.accessToken == rejectedAccessToken
            if (!oauth.accessToken.isNullOrBlank() && !expired && !rejected) return@withLock config

            val tokenEndpoint = oauth.tokenEndpoint ?: return@withLock config
            // The persisted endpoint is re-validated on every refresh; a
            // poisoned or legacy value must never receive a credential POST automatically.
            McpEndpointPolicy.validateEndpoint(tokenEndpoint, config.serverUrl)?.let { rejection ->
                Log.w(TAG, "Refusing token refresh for ${config.commonOptions.name}: $rejection")
                return@withLock config
            }
            val clientId = oauth.clientId ?: return@withLock config
            runCatching {
                val updated = refreshThenPersist(
                    refresh = {
                        val token = oauthClient.refreshToken(
                            OAuthHttpClient.RefreshTokenRequest(
                                tokenEndpoint = tokenEndpoint,
                                clientId = clientId,
                                clientSecret = oauth.clientSecret,
                                refreshToken = oauth.refreshToken,
                                resources = listOf(McpOAuthDiscoveryClient.canonicalResource(config.serverUrl)),
                                scope = oauth.scope,
                            )
                        )
                        oauth.copy(
                            accessToken = token.accessToken,
                            refreshToken = token.refreshToken ?: oauth.refreshToken,
                            expiresAt = computeExpiry(token.expiresIn),
                            scope = token.scope ?: oauth.scope,
                        )
                    },
                    persist = { persistOAuthState(config.id, it) },
                )
                config.clone(commonOptions = config.commonOptions.copy(oauth = updated))
            }.getOrElse {
                Log.w(TAG, "Token refresh failed for ${config.commonOptions.name}: ${it.message}")
                config
            }
        }
    }

    suspend fun needsAuthorization(config: McpServerConfig, error: Throwable): Boolean {
        if (looksUnauthorized(error) && config.commonOptions.oauth?.enabled == true) {
            // A server that never sent expires_in stores expiresAt = 0, which reads as "never
            // expires", so the refresh token was never used and every 401 asked the user to log in
            // again. Try the refresh token once; the next call or reconnect picks up the new token.
            val oauth = config.commonOptions.oauth ?: return true
            if (shouldRefreshAfterUnauthorized(oauth, error)) {
                val refreshed = ensureFreshToken(config, rejectedAccessToken = oauth.accessToken)
                if (refreshed.commonOptions.oauth?.accessToken != oauth.accessToken) return false
            }
            return true
        }
        if (config.commonOptions.headers.any { it.first.equals("Authorization", ignoreCase = true) }) {
            return false
        }
        return runCatching { discoveryClient.discoverProtectedResource(config.serverUrl) }
            .onFailure {
                Log.i(TAG, "OAuth probe failed for ${config.commonOptions.name}: ${it.message}")
            }
            .isSuccess
    }

    private suspend fun authorize(config: McpServerConfig, context: Context) = withContext(Dispatchers.IO) {
        val serverUrl = config.serverUrl
        require(serverUrl.isNotBlank()) { context.getString(R.string.mcp_oauth_error_no_url) }

        val protectedResource = discoveryClient.discoverProtectedResource(serverUrl)
        val issuer = protectedResource.authorizationServers.firstOrNull()
            ?: error(context.getString(R.string.mcp_oauth_error_no_auth_server))
        val metadata = discoveryClient.discoverAuthorizationServer(issuer, serverUrl)
        val authorizationEndpoint = metadata.authorizationEndpoint
            ?: error(context.getString(R.string.mcp_oauth_error_no_authorization_endpoint))
        McpEndpointPolicy.validateEndpoint(authorizationEndpoint, serverUrl)?.let {
            error(context.getString(R.string.mcp_oauth_error_authorization_endpoint_rejected, it))
        }
        val tokenEndpoint = metadata.tokenEndpoint
            ?: error(context.getString(R.string.mcp_oauth_error_no_token_endpoint))
        McpEndpointPolicy.validateEndpoint(tokenEndpoint, serverUrl)?.let {
            error(context.getString(R.string.mcp_oauth_error_token_endpoint_rejected, it))
        }
        val scope = config.commonOptions.oauth?.scope
            ?: protectedResource.scopesSupported?.joinToString(" ")
            ?: metadata.scopesSupported?.joinToString(" ")

        val pkce = oauthClient.generatePkce()
        val state = oauthClient.generateState()
        val resource = McpOAuthDiscoveryClient.canonicalResource(serverUrl)
        val callbackSession = callbackServer.openSession(context, state)
        try {
            val redirectUri = callbackSession.redirectUri
            check(redirectUri == MCP_OAUTH_REDIRECT_URI) {
                context.getString(R.string.mcp_oauth_error_callback_mismatch, redirectUri)
            }
            val existing = config.commonOptions.oauth
            val canReuseClient = existing?.redirectUri == redirectUri && !existing.clientId.isNullOrBlank()
            var clientId = existing?.clientId.takeIf { canReuseClient }
            var clientSecret = existing?.clientSecret.takeIf { canReuseClient }
            if (clientId.isNullOrBlank()) {
                val registrationEndpoint = metadata.registrationEndpoint
                    ?: error(context.getString(R.string.mcp_oauth_error_no_client_id))
                McpEndpointPolicy.validateEndpoint(registrationEndpoint, serverUrl)?.let {
                    error(context.getString(R.string.mcp_oauth_error_registration_endpoint_rejected, it))
                }
                val registration = oauthClient.registerClient(
                    registrationEndpoint = registrationEndpoint,
                    request = OAuthHttpClient.ClientRegistrationRequest(
                        clientName = config.commonOptions.name.ifBlank { "Axon Agent" },
                        redirectUris = listOf(redirectUri),
                        scope = scope,
                    ),
                )
                clientId = registration.clientId
                clientSecret = registration.clientSecret
            }

            persistOAuthState(
                config.id,
                (existing ?: McpOAuthState()).copy(
                    enabled = true,
                    clientId = clientId,
                    clientSecret = clientSecret,
                    authorizationEndpoint = authorizationEndpoint,
                    tokenEndpoint = tokenEndpoint,
                    registrationEndpoint = metadata.registrationEndpoint,
                    redirectUri = redirectUri,
                    scope = scope,
                )
            )

            val authorizationUrl = oauthClient.buildAuthorizationUrl(
                OAuthHttpClient.AuthorizationRequest(
                    authorizationEndpoint = authorizationEndpoint,
                    clientId = clientId,
                    redirectUri = redirectUri,
                    pkce = pkce,
                    state = state,
                    scope = scope,
                    resources = listOf(resource),
                )
            )
            withContext(Dispatchers.Main) {
                authorizationLauncher.launch(context, authorizationUrl)
            }

            val callback = callbackSession.awaitCallback(OAUTH_CALLBACK_TIMEOUT)
                ?: error(context.getString(R.string.mcp_oauth_error_timeout))
            callback.error?.let { error(buildAuthorizationError(context, it, callback.errorDescription)) }
            val code = callback.code ?: error(context.getString(R.string.mcp_oauth_error_no_code))

            val token = oauthClient.exchangeAuthorizationCode(
                OAuthHttpClient.AuthorizationCodeTokenRequest(
                    tokenEndpoint = tokenEndpoint,
                    clientId = clientId,
                    clientSecret = clientSecret,
                    code = code,
                    codeVerifier = pkce.verifier,
                    redirectUri = redirectUri,
                    resources = listOf(resource),
                )
            )
            persistOAuthState(
                config.id,
                McpOAuthState(
                    enabled = true,
                    clientId = clientId,
                    clientSecret = clientSecret,
                    authorizationEndpoint = authorizationEndpoint,
                    tokenEndpoint = tokenEndpoint,
                    registrationEndpoint = metadata.registrationEndpoint,
                    redirectUri = redirectUri,
                    scope = token.scope ?: scope,
                    accessToken = token.accessToken,
                    refreshToken = token.refreshToken,
                    expiresAt = computeExpiry(token.expiresIn),
                )
            )
        } finally {
            withContext(NonCancellable) {
                callbackSession.close()
            }
        }
    }

    private fun buildAuthorizationError(context: Context, error: String, description: String?): String =
        context.getString(
            R.string.mcp_oauth_error_failed,
            if (description.isNullOrBlank()) error else "$error ($description)",
        )

    private suspend fun persistOAuthState(configId: Uuid, oauth: McpOAuthState?) {
        settingsStore.update { old ->
            old.copy(
                mcpServers = old.mcpServers.map { server ->
                    if (server.id != configId) server
                    else server.clone(commonOptions = server.commonOptions.copy(oauth = oauth))
                }
            )
        }
    }

    private fun computeExpiry(expiresIn: Long?): Long =
        if (expiresIn != null && expiresIn > 0) {
            System.currentTimeMillis() + expiresIn * 1000
        } else {
            0L
        }

    private fun looksUnauthorized(error: Throwable): Boolean = looksUnauthorizedError(error)
}

/** Whether a 401 from an OAuth server should first try the stored refresh token. */
internal fun shouldRefreshAfterUnauthorized(oauth: McpOAuthState?, error: Throwable): Boolean =
    oauth != null && oauth.enabled &&
        !oauth.refreshToken.isNullOrBlank() &&
        !oauth.tokenEndpoint.isNullOrBlank() &&
        !oauth.clientId.isNullOrBlank() &&
        looksUnauthorizedError(error)

private fun looksUnauthorizedError(error: Throwable): Boolean {
    val message = generateSequence(error) { it.cause }
        .mapNotNull { it.message }
        .joinToString(" ")
        .lowercase()
    return message.contains("401") ||
        message.contains("unauthorized") ||
        message.contains("invalid_token") ||
        message.contains("invalid access token") ||
        message.contains("missing or invalid")
}
