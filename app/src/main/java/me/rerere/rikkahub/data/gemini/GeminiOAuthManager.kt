package me.rerere.rikkahub.data.gemini

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.util.Log
import io.ktor.http.ContentType
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import me.rerere.common.http.await
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Loopback OAuth against Google's installed-app client, the same one Antigravity ships.
 *
 * Google issues that client as a desktop app rather than a public one, so the token exchange is
 * authenticated with a client secret. P12: it also carries a PKCE leg (S256), as RFC 8252 asks of
 * native apps and as Codex and MCP sign-ins do: a code another app on the phone catches at the
 * loopback redirect is useless without the verifier. `access_type=offline` plus `prompt=consent`
 * are what make Google return a refresh token at all.
 */
class GeminiOAuthManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val client: OkHttpClient,
    private val repository: GeminiAccountRepository,
) {
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var callbackPort: Int? = null
    /** A sign-in waiting for its callback, by its state: where the code comes back to, and its PKCE verifier. */
    private class LoginSession(val redirectUri: String, val verifier: String)
    private val sessions = ConcurrentHashMap<String, LoginSession>()
    private val _status = MutableStateFlow<GeminiOAuthStatus>(GeminiOAuthStatus.Idle)
    val status: StateFlow<GeminiOAuthStatus> = _status.asStateFlow()

    fun startLogin() {
        val state = randomUrlSafe(32)
        try {
            check(isConfigured) { NOT_CONFIGURED }
            val port = ensureCallbackServer()
            val redirect = "http://localhost:$port$CALLBACK_PATH"
            val verifier = randomUrlSafe(64)
            sessions[state] = LoginSession(redirect, verifier)
            _status.value = GeminiOAuthStatus.Waiting

            val authUrl = Uri.parse(AUTHORIZE_URL).buildUpon().apply {
                geminiAuthorizeParameters(redirect, state, geminiPkceChallenge(verifier)).forEach { (name, value) ->
                    appendQueryParameter(name, value)
                }
            }.build()
            context.startActivity(
                Intent(Intent.ACTION_VIEW, authUrl).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            markLoginInProgress()
        } catch (error: Throwable) {
            sessions.remove(state)
            clearLoginMarker()
            _status.value = GeminiOAuthStatus.Error(
                if (error.message == CALLBACK_PORTS_UNAVAILABLE) {
                    // Name the port so the fix ("close the app using it") is
                    // actionable instead of a generic message.
                    context.getString(R.string.gemini_oauth_port_busy, CALLBACK_PORTS.first())
                } else {
                    error.message ?: "Unable to open the Google sign-in page"
                }
            )
        }
    }

    fun consumeResult() {
        _status.value = GeminiOAuthStatus.Idle
    }

    // ---- Crash/interrupt recovery + explicit cancel ----------------------

    private val markerPrefs by lazy {
        context.getSharedPreferences("gemini_oauth_marker", Context.MODE_PRIVATE)
    }

    /**
     * Epoch of a login started in the last [LOGIN_MARKER_WINDOW_MS] that never
     * reached a terminal state (the process usually dies while the browser is open: the app
     * is backgrounded for the whole consent round-trip). Null when nothing is pending.
     */
    fun interruptedLoginAtMs(now: Long = System.currentTimeMillis()): Long? {
        val started = markerPrefs.getLong(KEY_LOGIN_STARTED_AT, 0L)
        return started.takeIf { it > 0L && now - it in 1..LOGIN_MARKER_WINDOW_MS }
    }

    private fun markLoginInProgress() {
        markerPrefs.edit().putLong(KEY_LOGIN_STARTED_AT, System.currentTimeMillis()).apply()
    }

    private fun clearLoginMarker() {
        markerPrefs.edit().remove(KEY_LOGIN_STARTED_AT).apply()
    }

    /**
     * Explicit cancel: tears down the loopback server (releasing the port),
     * forgets every pending state and clears the interrupted marker, so backing out of the
     * browser leaves nothing dangling for the process lifetime.
     */
    @Synchronized
    fun cancel() {
        runCatching { server?.stop(200, 500) }
        server = null
        callbackPort = null
        sessions.clear()
        clearLoginMarker()
        _status.value = GeminiOAuthStatus.Idle
    }

    @Synchronized
    private fun ensureCallbackServer(): Int {
        callbackPort?.let { return it }
        var lastError: Throwable? = null
        for (port in CALLBACK_PORTS) {
            try {
                server = embeddedServer(CIO, host = "127.0.0.1", port = port) {
                    routing {
                        get(CALLBACK_PATH) {
                            val callbackState = call.request.queryParameters["state"]
                            val code = call.request.queryParameters["code"]
                            val error = call.request.queryParameters["error"]
                            val session = callbackState?.let(sessions::remove)
                            when {
                                session == null -> {
                                    clearLoginMarker()
                                    _status.value = GeminiOAuthStatus.Error("OAuth state mismatch")
                                    call.respondText(callbackPage(false), ContentType.Text.Html)
                                }

                                !error.isNullOrBlank() -> {
                                    clearLoginMarker()
                                    _status.value = GeminiOAuthStatus.Error(error)
                                    call.respondText(callbackPage(false), ContentType.Text.Html)
                                }

                                code.isNullOrBlank() -> {
                                    clearLoginMarker()
                                    _status.value =
                                        GeminiOAuthStatus.Error("Missing authorization code")
                                    call.respondText(callbackPage(false), ContentType.Text.Html)
                                }

                                else -> {
                                    call.respondText(callbackPage(true), ContentType.Text.Html)
                                    scope.launch {
                                        try {
                                            awaitNetworkUnblocked()
                                            val account = exchangeCode(code, session)
                                            clearLoginMarker()
                                            _status.value = GeminiOAuthStatus.Success(account.id)
                                        } catch (error: Throwable) {
                                            Log.e(
                                                TAG,
                                                "OAuth token exchange failed: " +
                                                    "${error::class.java.name}: ${error.message}",
                                                error,
                                            )
                                            clearLoginMarker()
                                            _status.value = GeminiOAuthStatus.Error(
                                                error.message ?: "OAuth token exchange failed"
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }.start(wait = false)
                callbackPort = port
                return port
            } catch (error: Throwable) {
                lastError = error
            }
        }
        throw IllegalStateException(CALLBACK_PORTS_UNAVAILABLE, lastError)
    }

    private suspend fun awaitNetworkUnblocked() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val connectivityManager = context.getSystemService(ConnectivityManager::class.java)
        suspendCancellableCoroutine { continuation ->
            lateinit var callback: ConnectivityManager.NetworkCallback
            callback = object : ConnectivityManager.NetworkCallback() {
                override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                    if (!blocked && continuation.isActive) {
                        runCatching { connectivityManager.unregisterNetworkCallback(callback) }
                        continuation.resume(Unit)
                    }
                }
            }
            continuation.invokeOnCancellation {
                runCatching { connectivityManager.unregisterNetworkCallback(callback) }
            }
            connectivityManager.registerDefaultNetworkCallback(callback)
        }
    }

    private suspend fun exchangeCode(code: String, session: LoginSession): GeminiAccount {
        val response = client.newCall(
            Request.Builder()
                .url(TOKEN_URL)
                .post(geminiTokenExchangeForm(code, session.redirectUri, session.verifier))
                .build()
        ).await()
        val body = me.rerere.ai.util.HttpBodyLimit.readCappedString(response, me.rerere.ai.util.HttpBodyLimit.CHAT_BYTES)
        if (!response.isSuccessful) {
            error("Token exchange failed: ${response.code}")
        }
        return repository.saveLogin(body)
    }

    private fun callbackPage(success: Boolean): String {
        val status = if (success) "success" else "error"
        val deepLink = "rikkahub://gemini/oauth?status=${URLEncoder.encode(status, Charsets.UTF_8.name())}"
        return """
            <!doctype html>
            <html>
              <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <meta http-equiv="refresh" content="0; url=$deepLink">
                <title>RikkaHub Gemini OAuth</title>
              </head>
              <body>
                <p>${if (success) "Returning to Axon Agent..." else "Sign-in failed."}</p>
                <p><a href="$deepLink">Return to RikkaHub</a></p>
                <script>
                  window.location.replace("$deepLink");
                  setTimeout(function () { window.location.href = "$deepLink"; }, 500);
                </script>
              </body>
            </html>
        """.trimIndent()
    }

    private fun randomUrlSafe(size: Int): String {
        val bytes = ByteArray(size)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    companion object {
        private const val TAG = "GeminiOAuthManager"
        private const val CALLBACK_PORTS_UNAVAILABLE = "OAuth callback ports are unavailable"

        // Google's Antigravity installed-app OAuth client. An installed-app client cannot hold a
        // confidential secret (every Antigravity install carries it), but it is Google's, so it
        // is not committed: the build reads it from local.properties (gemini.oauth.clientId /
        // gemini.oauth.clientSecret) or the GEMINI_OAUTH_CLIENT_ID / _SECRET env vars.
        val CLIENT_ID: String get() = BuildConfig.GEMINI_OAUTH_CLIENT_ID
        val CLIENT_SECRET: String get() = BuildConfig.GEMINI_OAUTH_CLIENT_SECRET

        /** False in a build made without the client; sign-in then says so. */
        val isConfigured: Boolean get() = CLIENT_ID.isNotBlank() && CLIENT_SECRET.isNotBlank()
        private const val NOT_CONFIGURED =
            "This build has no Gemini sign-in client: set gemini.oauth.clientId and " +
                "gemini.oauth.clientSecret in local.properties and rebuild."
        const val TOKEN_URL = "https://oauth2.googleapis.com/token"
        const val AUTHORIZE_URL = "https://accounts.google.com/o/oauth2/v2/auth"

        // cclog and experimentsandconfigs are Antigravity-specific and are part of what the
        // consent screen is registered for, so the grant is rejected without them.
        const val SCOPES = "https://www.googleapis.com/auth/cloud-platform " +
            "https://www.googleapis.com/auth/userinfo.email " +
            "https://www.googleapis.com/auth/userinfo.profile " +
            "https://www.googleapis.com/auth/cclog " +
            "https://www.googleapis.com/auth/experimentsandconfigs"
        private const val CALLBACK_PATH = "/oauth-callback"

        /** A started login older than this is stale, not resumable. */
        private const val LOGIN_MARKER_WINDOW_MS = 5 * 60 * 1000L
        private const val KEY_LOGIN_STARTED_AT = "login_started_at"

        // Antigravity registers a single fixed loopback port with the OAuth client, so unlike a
        // free-choice port there is nothing to fall back to if it is taken.
        private val CALLBACK_PORTS = listOf(51121)
    }
}

/** P12: the PKCE S256 challenge for [verifier] (RFC 7636 4.2): base64url of its SHA-256, no padding. */
internal fun geminiPkceChallenge(verifier: String): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(
        java.security.MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
    )

/** The sign-in page's query: Google's offline consent, the state, and (P12) the PKCE challenge. */
internal fun geminiAuthorizeParameters(redirect: String, state: String, challenge: String): List<Pair<String, String>> = listOf(
    "response_type" to "code",
    "client_id" to GeminiOAuthManager.CLIENT_ID,
    "redirect_uri" to redirect,
    "scope" to GeminiOAuthManager.SCOPES,
    "state" to state,
    "access_type" to "offline",
    "prompt" to "consent",
    "code_challenge" to challenge,
    "code_challenge_method" to "S256",
)

/** The code exchange: the client's credentials, the code and (P12) the verifier the challenge was made from. */
internal fun geminiTokenExchangeForm(code: String, redirectUri: String, verifier: String): FormBody =
    FormBody.Builder()
        .add("client_id", GeminiOAuthManager.CLIENT_ID)
        .add("client_secret", GeminiOAuthManager.CLIENT_SECRET)
        .add("code", code)
        .add("grant_type", "authorization_code")
        .add("redirect_uri", redirectUri)
        .add("code_verifier", verifier)
        .build()

sealed interface GeminiOAuthStatus {
    data object Idle : GeminiOAuthStatus
    data object Waiting : GeminiOAuthStatus
    data class Success(val accountId: String) : GeminiOAuthStatus
    data class Error(val message: String) : GeminiOAuthStatus
}
