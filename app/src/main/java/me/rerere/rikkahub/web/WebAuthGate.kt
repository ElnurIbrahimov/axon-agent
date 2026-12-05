package me.rerere.rikkahub.web

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond
import java.io.File
import me.rerere.rikkahub.web.dto.ErrorResponse

/**
 * The per-request auth gate lives in its own installable function
 * so a real Ktor test application can exercise it end to end (status codes, bearer vs
 * cookie credential selection, session revocation), instead of only the pure decision
 * functions. `configureWebApi` installs exactly this with the live SettingsStore behind it.
 */
internal fun Application.installWebAuthGate(
    filesDir: File,
    webSessions: WebSessions,
    passwordProvider: suspend () -> String,
) {
    intercept(ApplicationCallPipeline.Plugins) {
        // Before anything else, on every path (the bootstrap routes and the SPA included): a
        // page on another site can re-resolve its own name to this phone (DNS rebinding) and
        // its requests then carry that foreign Host.
        if (!isAllowedWebHost(call.request.headers[HttpHeaders.Host])) {
            call.respond(
                HttpStatusCode(421, "Misdirected Request"),
                ErrorResponse("Unknown host", 421),
            )
            finish()
            return@intercept
        }
        val path = call.request.path()
        if (!isWebAuthGatedPath(path)) return@intercept
        when (evaluateWebAuth(passwordProvider, call, filesDir, webSessions)) {
            WebAuthDecision.PASS -> Unit
            WebAuthDecision.DENY_NO_PASSWORD -> {
                call.respond(
                    HttpStatusCode.Forbidden,
                    ErrorResponse("Access password is not configured", HttpStatusCode.Forbidden.value),
                )
                finish()
            }
            WebAuthDecision.DENY_UNAUTHORIZED -> {
                call.respond(
                    HttpStatusCode.Unauthorized,
                    ErrorResponse("Unauthorized", HttpStatusCode.Unauthorized.value),
                )
                finish()
            }
        }
    }
}

/** Resolves the live password, credential and session state for one request. */
internal suspend fun evaluateWebAuth(
    passwordProvider: suspend () -> String,
    call: ApplicationCall,
    filesDir: File,
    webSessions: WebSessions,
): WebAuthDecision {
    // Load-guarded: the placeholder password would decide the gate
    // against config that has not loaded yet (blank password vs a provisioned one).
    val password = passwordProvider()
    val token = extractAccessToken(
        authorizationHeader = call.request.headers[HttpHeaders.Authorization],
        cookieToken = cookieTokenFor(
            method = call.request.httpMethod,
            path = call.request.path(),
            cookieToken = parseCookieHeaderValue(call.request.headers[HttpHeaders.Cookie], WEB_ACCESS_COOKIE_NAME),
        ),
    )
    val secret = effectiveWebAuthSecret(password, filesDir)
    return decideWebAuth(
        password = password,
        token = token,
        verifyToken = { candidate -> verifyWebJwt(secret, candidate) },
        sessionIdOf = { candidate -> webJwtSessionId(secret, candidate) },
        // touch() returns false for a revoked/unknown session, so a revoked device is
        // rejected on its very next request while its sibling sessions keep working.
        sessionExists = { sessionId -> webSessions.touch(sessionId) },
    )
}

/**
 * The bearer header (API calls) or the session cookie (GET/media). The `?access_token=`
 * query fallback is deliberately gone: tokens in URLs leak through browser history, server
 * logs and Referer headers.
 */
internal fun extractAccessToken(authorizationHeader: String?, cookieToken: String?): String? {
    return extractBearerToken(authorizationHeader)
        ?: cookieToken?.takeIf { it.isNotBlank() }
}

private fun extractBearerToken(authorizationHeader: String?): String? {
    if (authorizationHeader.isNullOrBlank()) return null
    val prefix = "Bearer "
    if (!authorizationHeader.startsWith(prefix, ignoreCase = true)) return null
    return authorizationHeader.substring(prefix.length).trim().takeIf { it.isNotEmpty() }
}

private val IPV4_LITERAL = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")

/**
 * Hosts the web companion answers to: IP literals (the phone's own addresses), localhost and
 * mDNS `.local` names. Any other name is refused - that is how a rebinding page arrives.
 */
internal fun isAllowedWebHost(hostHeader: String?): Boolean {
    // No Host at all is not a browser (every browser sends one), and rebinding needs a browser.
    val raw = hostHeader?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return true
    if (raw.startsWith("[")) return raw.indexOf(']') > 1
    val host = raw.substringBefore(':')
    return host == "localhost" || host.endsWith(".local") || IPV4_LITERAL.matches(host)
}
