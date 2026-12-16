package me.rerere.rikkahub.web

import io.ktor.http.HttpHeaders
import io.ktor.server.sse.ServerSSESession
import java.io.File
import kotlin.time.Duration
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The event the browser gets just before a stream is ended because its sign-in stopped being
 * accepted; the web UI treats it as a 401 (it opens the sign-in form and does not reconnect).
 */
internal const val SIGNED_OUT_EVENT = "signed_out"

/**
 * The gate checks a request once, when it starts, and an SSE stream is one request that runs for
 * hours: revoking a browser (one session, or every one) or changing the password left its open
 * streams running, so a signed-out browser kept seeing every reply and setting. A stream now runs
 * under this guard, which checks the token it was opened with the way the gate would, on every
 * heartbeat.
 */
class WebStreamGuard(
    private val filesDir: File,
    private val webSessions: WebSessions,
    private val passwordProvider: suspend () -> String,
) {
    /** True while [token] would still pass the gate: same password and salt, session not revoked. */
    suspend fun accepts(token: String?): Boolean {
        val password = passwordProvider()
        val secret = effectiveWebAuthSecret(password, filesDir)
        return decideWebAuth(
            password = password,
            token = token,
            verifyToken = { verifyWebJwt(secret, it) },
            sessionIdOf = { webJwtSessionId(secret, it) },
            // Read-only: a heartbeat is not the browser being seen.
            sessionExists = { id -> webSessions.list().any { it.id == id } },
        ) == WebAuthDecision.PASS
    }
}

/**
 * Runs [stream], the body of an SSE handler, while the bearer token this call was opened with is
 * still accepted, checking every [period] (the stream's heartbeat). Once it is not, the browser gets
 * a [SIGNED_OUT_EVENT] and the response ends. A [stream] that ends (or fails) on its own ends this
 * as before.
 */
internal suspend fun ServerSSESession.streamWhileSignedIn(
    guard: WebStreamGuard,
    period: Duration,
    stream: suspend () -> Unit,
) {
    val token = extractAccessToken(call.request.headers[HttpHeaders.Authorization], cookieToken = null)
    var signedOut = false
    coroutineScope {
        val body = launch { stream() }
        val watch = launch {
            while (true) {
                delay(period)
                if (!guard.accepts(token)) {
                    signedOut = true
                    body.cancel()
                    return@launch
                }
            }
        }
        body.join()
        watch.cancel()
    }
    if (signedOut) send(data = "{}", event = SIGNED_OUT_EVENT)
}
