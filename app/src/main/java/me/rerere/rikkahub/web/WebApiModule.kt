package me.rerere.rikkahub.web

import android.content.Context
import android.util.Log
import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.plugins.statuspages.StatusPagesConfig
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.filesInUse
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ErrorResponse
import me.rerere.rikkahub.web.dto.WebAuthPairRequest
import me.rerere.rikkahub.web.dto.WebAuthTokenRequest
import me.rerere.rikkahub.web.dto.WebAuthTokenResponse
import me.rerere.rikkahub.web.routes.aiIconRoutes
import me.rerere.rikkahub.web.routes.assetsRoutes
import me.rerere.rikkahub.web.routes.conversationRoutes
import me.rerere.rikkahub.web.routes.crewRoutes
import me.rerere.rikkahub.web.routes.eventsRoutes
import me.rerere.rikkahub.web.routes.filesRoutes
import me.rerere.rikkahub.web.routes.folderRoutes
import me.rerere.rikkahub.web.routes.settingsRoutes
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.first

private const val TAG = "WebApiModule"
private const val WEB_JWT_ISSUER = "rikkahub-web"
private const val WEB_JWT_AUDIENCE = "rikkahub-web-client"
private const val WEB_JWT_SUBJECT = "web-access"

/**
 * Token lifetime. Capped at 24h (was 30 days): the bearer token lives in localStorage on
 * every browser that ever logged in, and "log out everywhere" is otherwise impossible.
 */
internal const val WEB_JWT_TTL_MILLIS = 24L * 60 * 60 * 1000
internal const val WEB_ACCESS_COOKIE_NAME = "rikkahub_web_token"
private const val WEB_AUTH_SALT_FILE = "web_auth_salt"

/**
 * Configure Web API for the Ktor application.
 * This should be called from app module when starting the web server.
 *
 * Example usage:
 * ```
 * startWebServer(port = 8080) {
 *     configureWebApi(context, chatService, conversationRepo, settingsStore, filesManager)
 * }
 * ```
 */
fun Application.configureWebApi(
    context: Context,
    chatService: ChatService,
    conversationRepo: ConversationRepository,
    folderRepo: FolderRepository,
    settingsStore: SettingsStore,
    filesManager: FilesManager,
    /** Named, individually revocable browser sessions, shared with the settings screen. */
    webSessions: WebSessions,
    /** Crew: the board a running crew task's card lists. */
    roomTaskStore: me.rerere.rikkahub.room.RoomTaskStore,
    /** Wi-Fi mode is served over TLS, so the session cookie is marked Secure there. */
    secureCookies: Boolean = false,
    /**
     * Who sent a call, for the login throttle. Behind the Wi-Fi mode TLS front every call arrives
     * from 127.0.0.1, so the front's own record of the real client is passed in there.
     */
    clientAddress: (ApplicationCall) -> String = { it.request.origin.remoteHost },
    /** Wrong passwords or pairing codes are piling up (see [LoginThrottle]): tell the phone. */
    onManyLoginFailures: () -> Unit = {},
) {
    val cookieFlags = webSessionCookieFlags(secureCookies)

    install(ContentNegotiation) {
        json(JsonInstant)
    }

    // Brute-force gate for the single-password login. State lives for the lifetime of the
    // configured server (recreated on restart) - good enough for a personal server.
    val loginThrottle = LoginThrottle(onManyFailures = onManyLoginFailures)

    // The JWT carries the session id; the per-request gate refuses tokens whose session is gone.

    install(StatusPages) {
        webApiErrorResponses()
    }

    // The live password, for the routes below that read the caller's session.
    val currentPassword: suspend () -> String = { settingsStore.settingsFlowRaw.first().webServerAccessPassword }
    // W6 - who uploaded which file, so a browser can remove its own fresh draft attachment.
    val uploadOwners = WebUploadOwners()
    // Live streams re-check the browser's sign-in on every heartbeat.
    val streamGuard = WebStreamGuard(context.filesDir, webSessions, currentPassword)

    routing {
        route("/api") {
            post("/auth/token") {
                // Security round - login no longer depends on the JWT toggle: the gate
                // always requires a token, and provisioning guarantees a password exists
                // whenever the server runs. Keeping the old toggle check would lock the
                // legitimate client out of a server whose gate is on.
                // Load-guarded read: the placeholder settings carry
                // a blank password and would reject every login until load completes.
                val settings = settingsStore.settingsFlowRaw.first()
                val accessPassword = settings.webServerAccessPassword
                if (accessPassword.isBlank()) {
                    throw BadRequestException("Access password is not configured")
                }

                val clientIp = clientAddress(call)
                val now = System.currentTimeMillis()
                // Counted as a failure up front (cleared on success): checking first and recording
                // after the password check let parallel requests all pass the check at once.
                loginThrottle.acquire(clientIp, now)?.let { retryAfterMillis ->
                    call.response.headers.append(
                        HttpHeaders.RetryAfter,
                        (retryAfterMillis / 1000).coerceAtLeast(1).toString()
                    )
                    throw TooManyRequestsException("Too many failed attempts; try again later")
                }

                val request = call.receiveBoundedJson<WebAuthTokenRequest>(AUTH_BODY_LIMIT_BYTES)
                if (!secureEquals(request.password, accessPassword)) {
                    loginThrottle.recordRejected(System.currentTimeMillis())
                    throw UnauthorizedException("Invalid password")
                }
                loginThrottle.recordSuccess(clientIp)

                val secret = effectiveWebAuthSecret(accessPassword, context.filesDir)
                // P0.6.2 - each login is a named session; the JWT carries its id so the
                // settings screen can list and revoke this browser without killing others.
                val session = webSessions.create(
                    deviceNameFromUserAgent(call.request.headers[HttpHeaders.UserAgent]),
                )
                val (token, expiresAt) = buildWebJwt(secret, sessionId = session.id)
                // Same-origin session cookie so GET/media requests (img, downloads) no longer
                // have to carry the bearer token in their URLs. Mutations keep using the
                // Authorization header, which a cross-site form cannot set - so the cookie
                // grants reads only and opens no CSRF surface. Built as a raw Set-Cookie
                // header (not a typed cookie API) so the exact attribute set is explicit.
                call.response.header(
                    HttpHeaders.SetCookie,
                    buildString {
                        append(WEB_ACCESS_COOKIE_NAME).append('=').append(token)
                        append("; Path=/; Max-Age=").append(WEB_JWT_TTL_MILLIS / 1000)
                        append(cookieFlags)
                    }
                )
                call.respond(
                    HttpStatusCode.OK,
                    WebAuthTokenResponse(
                        token = token,
                        expiresAt = expiresAt
                    )
                )
            }

            // Pairing bootstrap: the phone displays a 2-minute
            // single-use code (Settings -> Web server), the browser exchanges it here for its
            // OWN named session token - no shared password typing on the client device.
            // Same per-IP throttle as the password login (a 6-digit code with unlimited
            // guesses would be a LAN brute-force target; the code itself also dies after
            // three wrong attempts, see PairingCodes.consume).
            post("/auth/pair") {
                val settings = settingsStore.settingsFlowRaw.first()
                val accessPassword = settings.webServerAccessPassword
                if (accessPassword.isBlank()) {
                    throw BadRequestException("Access password is not configured")
                }

                val clientIp = clientAddress(call)
                val now = System.currentTimeMillis()
                // Counted as a failure up front (cleared on success): checking first and recording
                // after the password check let parallel requests all pass the check at once.
                // Per address only: the shared password budget does not apply to single-use codes.
                loginThrottle.acquire(clientIp, now, countGlobally = false)?.let { retryAfterMillis ->
                    call.response.headers.append(
                        HttpHeaders.RetryAfter,
                        (retryAfterMillis / 1000).coerceAtLeast(1).toString(),
                    )
                    throw TooManyRequestsException("Too many failed attempts; try again later")
                }

                val request = call.receiveBoundedJson<WebAuthPairRequest>(AUTH_BODY_LIMIT_BYTES)
                if (!PairingCodeHub.codes.consume(request.code)) {
                    throw UnauthorizedException("Invalid or expired pairing code")
                }
                loginThrottle.recordSuccess(clientIp, countedGlobally = false)

                val secret = effectiveWebAuthSecret(accessPassword, context.filesDir)
                val session = webSessions.create(
                    deviceNameFromUserAgent(call.request.headers[HttpHeaders.UserAgent]) + " (paired)",
                )
                val (token, expiresAt) = buildWebJwt(secret, sessionId = session.id)
                call.response.header(
                    HttpHeaders.SetCookie,
                    buildString {
                        append(WEB_ACCESS_COOKIE_NAME).append('=').append(token)
                        append("; Path=/; Max-Age=").append(WEB_JWT_TTL_MILLIS / 1000)
                        append(cookieFlags)
                    },
                )
                call.respond(HttpStatusCode.OK, WebAuthTokenResponse(token = token, expiresAt = expiresAt))
            }

            // Revoke every outstanding token: rotating the salt changes the HMAC secret, so
            // tokens signed before this call stop verifying immediately.
            post("/auth/revoke") {
                rotateWebAuthSalt(context.filesDir)
                // P0.6.2 - the global logout also drops every named session.
                webSessions.revokeAll()
                // Expire the HttpOnly session cookie too: it
                // authorizes GET/media requests on its own, so logging out must clear it
                // server-side, not rely on the client deleting its bearer token.
                call.response.header(
                    HttpHeaders.SetCookie,
                    "$WEB_ACCESS_COOKIE_NAME=; Path=/; Max-Age=0$cookieFlags",
                )
                call.respond(HttpStatusCode.OK, mapOf("status" to "revoked"))
            }

            // W5 - "Sign out" ends only this browser's session; /auth/revoke above signs out everywhere.
            webLogoutRoute(webSessions, context.filesDir, cookieFlags, currentPassword)

            // P0.6.2 - connected browsers (name + created/last-seen) for the settings UI; the
            // asking browser's own session is marked (W5, the web UI's Devices list).
            get("/auth/sessions") {
                call.respond(
                    webSessions.list().toWebSessionDtos(callerWebSessionId(call, currentPassword(), context.filesDir)),
                )
            }

            // P0.6.2 - revoke exactly one browser; the others keep working (their tokens
            // still name live sessions).
            post("/auth/sessions/{id}/revoke") {
                val sessionId = call.parameters["id"].orEmpty()
                if (sessionId.isBlank() || !webSessions.revoke(sessionId)) {
                    throw NotFoundException("Session not found")
                }
                call.respond(HttpStatusCode.OK, mapOf("status" to "revoked"))
            }

            aiIconRoutes(context)

            // Auth is evaluated PER REQUEST. The previous code sampled the JWT flag once at
            // server start, so toggling it (or the password) in Settings could leave every
            // route below permanently open or permanently locked until a service restart.
            //
            // The gate binds to Application.intercept (the compiled receiver;
            // Ktor routing nodes expose no public intercept extension), so it runs on the
            // APPLICATION pipeline and sees EVERY call - including the SPA at "/" and its
            // assets served by the :web module. Gate only API paths (see
            // [isWebAuthGatedPath]): gating "/" 401'd the login page itself, so a fresh
            // browser could never bootstrap.
            //
            // The gate now lives in [installWebAuthGate] so a real
            // Ktor test application covers it end to end (WebAuthServerTest).
            installWebAuthGate(
                filesDir = context.filesDir,
                webSessions = webSessions,
                passwordProvider = { settingsStore.settingsFlowRaw.first().webServerAccessPassword },
            )

            // P0.6.4 - the browser polls this after a 428; only a status string is exposed.
            get("/device-confirmations/{id}") {
                val id = call.parameters["id"].orEmpty()
                if (id.isBlank()) throw BadRequestException("Missing confirmation id")
                call.respond(
                    mapOf(
                        "id" to id,
                        "state" to DeviceConfirmationHub.gate.state(id).name.lowercase(),
                    ),
                )
            }

            conversationRoutes(chatService, conversationRepo, folderRepo, settingsStore, context, streamGuard, roomTaskStore)
            crewRoutes(chatService, conversationRepo, settingsStore)
            folderRoutes(chatService, folderRepo, settingsStore)
            eventsRoutes(chatService, conversationRepo, folderRepo, settingsStore, streamGuard)
            settingsRoutes(settingsStore, context)
            filesRoutes(
                filesManager = filesManager,
                context = context,
                uploadOwners = uploadOwners,
                callerSessionId = { call -> callerWebSessionId(call, currentPassword(), context.filesDir) },
                // What Files -> Clean keeps: chats, settings, drafts and kept queued messages.
                filesInUse = {
                    val koin = org.koin.core.context.GlobalContext.get()
                    filesInUse(conversationRepo, settingsStore, koin.get(), koin.get())
                },
            )
            assetsRoutes(context)

            // Unmatched GET /api/** paths must answer with the JSON 404
            // (StatusPages shape), not the SPA: the static route's GET tailcard otherwise
            // catches them and returns index.html with 200, which clients surfaced as a
            // raw SyntaxError instead of the API error. Literal /api routes above win over
            // this tailcard; non-GET methods already fall through to the default 404.
            get("{...}") {
                throw NotFoundException("Not found")
            }
        }

        // Outside /api, so it loads before sign-in like the SPA's own files.
        mermaidVendorRoute(context)
    }
}

/**
 * How the web API answers a failure. An [ApiException] carries its own status: a request body that
 * is not valid JSON for its route is one (400, raised where the body is decoded, see
 * [decodeBodyJson]). Anything else is a 500, logged with its stack, that never echoes the
 * exception text.
 */
internal fun StatusPagesConfig.webApiErrorResponses() {
    status(HttpStatusCode.NotFound) { call, status ->
        call.respond(status, ErrorResponse("Not Found", status.value))
    }
    exception<ApiException> { call, cause ->
        call.respond(cause.status, ErrorResponse(cause.message, cause.status.value))
    }
    exception<Throwable> { call, cause ->
        // Never echo exception text to the client - it can carry file paths, URLs with
        // credentials, or provider error bodies. Keep the detail in the app log only.
        runCatching { Log.e(TAG, "Unhandled web API error on ${call.request.path()}", cause) }
        call.respond(
            HttpStatusCode.InternalServerError,
            ErrorResponse("Internal server error", 500)
        )
    }
}

/** Where the workbench preview page loads Mermaid from. */
internal const val MERMAID_VENDOR_PATH = "/vendor/mermaid.min.js"

/**
 * The web workbench draws Mermaid diagrams in its sandboxed preview page with the Mermaid build the
 * app already ships for its own diagram view, so the web UI loads no code from a CDN. It is a
 * public library, not user data, so it is served without sign-in.
 */
internal fun Route.mermaidVendorRoute(context: Context) {
    get(MERMAID_VENDOR_PATH) {
        val input = try {
            context.assets.open("html/mermaid.min.js")
        } catch (e: IOException) {
            Log.w(TAG, "The bundled mermaid.min.js could not be opened", e)
            throw NotFoundException("Not found")
        }
        call.response.header(HttpHeaders.CacheControl, "public, max-age=86400")
        // The writer runs after this handler returns, so the file is closed only once it is sent.
        call.respondOutputStream(contentType = ContentType.Text.JavaScript) {
            input.use { stream -> stream.copyTo(this) }
        }
    }
}

/**
 * Mixes the persisted revocation salt into the HMAC secret. `POST /api/auth/revoke` rotates
 * the salt file, which invalidates every token ever issued - without touching the password.
 */
internal fun effectiveWebAuthSecret(accessPassword: String, filesDir: File): String {
    val salt = loadWebAuthSalt(filesDir) ?: return accessPassword
    return "$accessPassword\u0000$salt"
}

internal fun loadWebAuthSalt(filesDir: File): String? = runCatching {
    File(filesDir, WEB_AUTH_SALT_FILE)
        .takeIf { it.isFile }
        ?.readText()
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
}.getOrNull()

internal fun rotateWebAuthSalt(filesDir: File): String {
    val random = ByteArray(32).also { SecureRandom().nextBytes(it) }
    val salt = Base64.getUrlEncoder().withoutPadding().encodeToString(random)
    File(filesDir, WEB_AUTH_SALT_FILE).writeText(salt)
    return salt
}

/**
 * Derives a fixed 32-byte HMAC key from the (password [+ salt]) secret: java-jwt rejects
 * HMAC keys shorter than 256 bits, and a user-chosen password may be short. Hashing also
 * decouples the signature strength from the password's length.
 */
internal fun deriveHmacKey(secret: String): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(secret.toByteArray(Charsets.UTF_8))

internal fun buildWebJwt(
    secret: String,
    sessionId: String? = null,
    issuedAtMillis: Long = System.currentTimeMillis(),
    ttlMillis: Long = WEB_JWT_TTL_MILLIS,
): Pair<String, Long> {
    val expiresAt = issuedAtMillis + ttlMillis
    val builder = JWT.create()
        .withIssuer(WEB_JWT_ISSUER)
        .withAudience(WEB_JWT_AUDIENCE)
        .withSubject(WEB_JWT_SUBJECT)
        .withIssuedAt(Date(issuedAtMillis))
        .withExpiresAt(Date(expiresAt))
    // The session id is what makes per-device revocation real:
    // the gate refuses a valid signature whose session has been revoked/expired away.
    if (sessionId != null) builder.withClaim(WEB_JWT_SESSION_CLAIM, sessionId)
    val token = builder.sign(Algorithm.HMAC256(deriveHmacKey(secret)))
    return token to expiresAt
}

/** Session id claim carried by tokens minted since P0.6.2; null for legacy tokens. */
internal const val WEB_JWT_SESSION_CLAIM = "sid"

/**
 * Returns the session id of a VALID token, or null when the token is invalid or was minted
 * before sessions existed (legacy tokens are accepted until they expire).
 */
internal fun webJwtSessionId(secret: String, token: String): String? = runCatching {
    buildWebJwtVerifier(secret).verify(token).getClaim(WEB_JWT_SESSION_CLAIM)?.asString()
}.getOrNull()

internal fun verifyWebJwt(secret: String, token: String): Boolean = runCatching {
    buildWebJwtVerifier(secret).verify(token)
    true
}.getOrDefault(false)

private fun buildWebJwtVerifier(secret: String): JWTVerifier {
    return JWT.require(Algorithm.HMAC256(deriveHmacKey(secret)))
        .withIssuer(WEB_JWT_ISSUER)
        .withAudience(WEB_JWT_AUDIENCE)
        .withSubject(WEB_JWT_SUBJECT)
        .build()
}

/**
 * Security round - the session cookie is a READ credential: accepted for GET/HEAD (media,
 * downloads) only. Mutations must present the Authorization header, which a cross-site
 * form cannot set; SameSite=Strict already blocks the cookie cross-site, and this makes
 * the "cookie grants reads only" contract true in code as well as comment.
 */
internal fun cookieTokenForMethod(method: HttpMethod, cookieToken: String?): String? =
    if (method == HttpMethod.Get || method == HttpMethod.Head) cookieToken else null

/**
 * R8.6: the cookie exists for what a browser loads without script - images and downloads under
 * /api/files and /api/assets. Every other read (chats, settings, the event stream) already sends
 * the bearer header, so the cookie a browser attaches on its own no longer opens them.
 */
internal fun cookieTokenFor(method: HttpMethod, path: String, cookieToken: String?): String? {
    val canonical = canonicalGatePath(path) ?: return null
    // A dot segment could step out of the media folders; browsers never send one.
    if (canonical.split('/').any { it == "." || it == ".." }) return null
    val media = canonical.startsWith("/api/files/") || canonical.startsWith("/api/assets/")
    return if (media) cookieTokenForMethod(method, cookieToken) else null
}

/**
 * The attributes every session cookie carries, after its Max-Age. Over HTTPS (Wi-Fi mode) it is
 * also Secure, so a browser never sends it back over plain HTTP.
 */
internal fun webSessionCookieFlags(secure: Boolean): String =
    "; HttpOnly; SameSite=Strict" + if (secure) "; Secure" else ""

/**
 * Reads a single cookie value out of a Cookie request header. Extracted (and tested) because
 * the typed cookie API differs across ktor-server versions.
 */
internal fun parseCookieHeaderValue(cookieHeader: String?, name: String): String? {
    if (cookieHeader.isNullOrBlank()) return null
    return cookieHeader.split(';')
        .asSequence()
        .map { it.trim() }
        .firstOrNull { it.startsWith("$name=") }
        ?.substring(name.length + 1)
        ?.takeIf { it.isNotEmpty() }
}

private fun secureEquals(left: String, right: String): Boolean {
    return MessageDigest.isEqual(left.toByteArray(Charsets.UTF_8), right.toByteArray(Charsets.UTF_8))
}

/**
 * Per-IP exponential backoff for the login endpoint: the first two failures are free, the
 * third failure starts a 1s pause, doubling per further failure up to 60s. Pure math with
 * an injected clock - covered by WebApiHardeningTest.
 *
 * Plus one budget for every address together: someone on the same Wi-Fi who moved through
 * spare addresses got fresh free tries on each, so the per-IP pause alone let a short password
 * be guessed in hours. Past [globalBudget] failures in [globalWindowMillis] nobody may try until
 * the window moves on, and after [noticeAfter] failures the phone is told ([onManyFailures],
 * once per window).
 */
internal class LoginThrottle(
    private val freeAttempts: Int = 3,
    private val baseDelayMillis: Long = 1_000,
    private val maxDelayMillis: Long = 60_000,
    private val globalBudget: Int = 30,
    private val globalWindowMillis: Long = 60 * 60_000L,
    private val noticeAfter: Int = 10,
    private val onManyFailures: () -> Unit = {},
) {
    private class Attempt(var failures: Int = 0, var lastFailureAtMillis: Long = 0)

    private val attempts = ConcurrentHashMap<String, Attempt>()

    /** When each attempt still counted as failed was made, from every address, oldest first. */
    private val globalFailures = ArrayDeque<Long>()
    private var lastNoticeAtMillis = Long.MIN_VALUE

    private fun pruneGlobal(nowMillis: Long) {
        while (globalFailures.isNotEmpty() && nowMillis - globalFailures.first() >= globalWindowMillis) {
            globalFailures.removeFirst()
        }
    }

    /**
     * A wrong password or pairing code, after [acquire] let the attempt through. Tells the phone
     * once per window when failures pile up.
     */
    fun recordRejected(nowMillis: Long) {
        val notify = synchronized(globalFailures) {
            pruneGlobal(nowMillis)
            val due = globalFailures.size >= noticeAfter &&
                (lastNoticeAtMillis == Long.MIN_VALUE || nowMillis - lastNoticeAtMillis >= globalWindowMillis)
            if (due) lastNoticeAtMillis = nowMillis
            due
        }
        if (notify) runCatching { onManyFailures() }.onFailure { Log.w(TAG, "sign-in failures notice failed", it) }
    }

    /** Milliseconds the caller must wait before retrying, or null when allowed now. */
    fun retryAfterMillis(ip: String, nowMillis: Long): Long? {
        val attempt = attempts[ip] ?: return null
        synchronized(attempt) {
            val allowedAt = attempt.lastFailureAtMillis + delayFor(attempt.failures)
            return (allowedAt - nowMillis).takeIf { it > 0 }
        }
    }

    /**
     * Check and count in one step: null (allowed) records this attempt as a failure until
     * [recordSuccess] clears it; otherwise the milliseconds to wait. Concurrent guesses each
     * count, so a burst cannot all pass a check none of them has recorded yet.
     */
    fun acquire(ip: String, nowMillis: Long, countGlobally: Boolean = true): Long? {
        // [countGlobally] false: a pairing code. Codes are single-use, short-lived and die after
        // three wrong tries, so they need no shared budget, and a device on the Wi-Fi burning
        // the password budget must not lock him out of pairing too.
        if (countGlobally) synchronized(globalFailures) {
            pruneGlobal(nowMillis)
            if (globalFailures.size >= globalBudget) {
                return (globalFailures.first() + globalWindowMillis - nowMillis).coerceAtLeast(1)
            }
        }
        val attempt = attempts.getOrPut(ip) { Attempt() }
        synchronized(attempt) {
            val wait = attempt.lastFailureAtMillis + delayFor(attempt.failures) - nowMillis
            if (wait > 0) return wait
            attempt.failures += 1
            attempt.lastFailureAtMillis = nowMillis
        }
        if (countGlobally) synchronized(globalFailures) { globalFailures.addLast(nowMillis) }
        return null
    }

    fun recordFailure(ip: String, nowMillis: Long) {
        val attempt = attempts.getOrPut(ip) { Attempt() }
        synchronized(attempt) {
            attempt.failures += 1
            attempt.lastFailureAtMillis = nowMillis
        }
    }

    fun recordSuccess(ip: String, countedGlobally: Boolean = true) {
        attempts.remove(ip)
        // The attempt [acquire] counted up front as failed was not.
        if (countedGlobally) synchronized(globalFailures) { globalFailures.removeLastOrNull() }
    }

    private fun delayFor(failures: Int): Long {
        if (failures < freeAttempts) return 0
        var delay = baseDelayMillis
        repeat(failures - freeAttempts) {
            delay = (delay * 2).coerceAtMost(maxDelayMillis)
        }
        return delay.coerceAtMost(maxDelayMillis)
    }
}

internal enum class WebAuthDecision { PASS, DENY_UNAUTHORIZED, DENY_NO_PASSWORD }

/**
 * Pure decision core for the per-request gate - covered by WebAuthGateTest.
 *
 * Security round: there is no no-auth state. The old `!enabled -> PASS` bypass meant the
 * upstream default (JWT toggle off, blank password) served every route anonymously to any
 * co-resident app on the device. The toggle no longer bypasses the gate, a blank password
 * can never pass, and provisioning ([ensureWebAuthConfigured]) guarantees a password is
 * generated before the server starts.
 */
internal fun decideWebAuth(
    password: String,
    token: String?,
    verifyToken: (String) -> Boolean,
    /** Session id of a valid token (null = legacy token without one). */
    sessionIdOf: (String) -> String? = { null },
    /** True while that session is still live (revoked sessions fail closed). */
    sessionExists: (String) -> Boolean = { true },
): WebAuthDecision = when {
    password.isBlank() -> WebAuthDecision.DENY_NO_PASSWORD
    token == null -> WebAuthDecision.DENY_UNAUTHORIZED
    !verifyToken(token) -> WebAuthDecision.DENY_UNAUTHORIZED
    else -> {
        val sessionId = sessionIdOf(token)
        if (sessionId != null && !sessionExists(sessionId)) {
            WebAuthDecision.DENY_UNAUTHORIZED
        } else {
            WebAuthDecision.PASS
        }
    }
}

/**
 * Which paths the application-wide auth interceptor gates.
 *
 * Only API traffic: the SPA ("/", static assets, manifest, sw.js) contains no user
 * data and must load BEFORE a token exists, otherwise the login flow can never start.
 * /api/auth/token mints the token, and icon assets render in the (unauthenticated) UI.
 *
 * The predicate must judge the SAME path Ktor routes on.
 * `ApplicationRequest.path()` returns the raw request target while routing matches on
 * percent-decoded segments, so `/%61pi/conversations` and `//api/conversations` reached
 * every gated handler with no token. Canonicalize exactly as routing does (split, drop
 * empty segments, decode each part); a malformed escape is gated rather than skipped.
 */
internal fun isWebAuthGatedPath(path: String): Boolean {
    val canonical = canonicalGatePath(path) ?: return true
    if (!canonical.startsWith("/api/")) return false
    if (canonical == "/api/auth/token") return false
    // The pairing exchange is the second bootstrap path: the
    // browser has no token yet when it presents the phone-displayed code.
    if (canonical == "/api/auth/pair") return false
    if (canonical.startsWith("/api/ai-icon")) return false
    return true
}

/**
 * Canonical form of a request path, matching how Ktor's router resolves segments: drop
 * empty segments (`//api/x` -> `/api/x`) and percent-decode each one (`/%61pi/x` -> `/api/x`).
 * Returns null when a segment carries an escape that cannot be decoded, so the caller can
 * fail closed instead of deciding on a path the router would never produce.
 */
internal fun canonicalGatePath(rawPath: String): String? {
    val segments = rawPath.substringBefore('?').split('/').filter { it.isNotEmpty() }
    // A non-local return inside map() makes the element type uninferable; decode into a list.
    val decoded = ArrayList<String>(segments.size)
    for (part in segments) {
        decoded += decodePathSegment(part) ?: return null
    }
    return decoded.joinToString("/", prefix = "/")
}

/** Percent-decode one path segment; null when an escape is malformed. */
private fun decodePathSegment(segment: String): String? {
    if ('%' !in segment) return segment
    val bytes = java.io.ByteArrayOutputStream(segment.length)
    var index = 0
    while (index < segment.length) {
        val char = segment[index]
        if (char == '%') {
            if (index + 2 >= segment.length) return null
            val value = segment.substring(index + 1, index + 3).toIntOrNull(16) ?: return null
            bytes.write(value)
            index += 3
        } else {
            bytes.write(char.toString().toByteArray(Charsets.UTF_8))
            index++
        }
    }
    return bytes.toByteArray().toString(Charsets.UTF_8)
}

/**
 * Creates the token salt if there is none. Called when the server starts: without a salt the
 * signing key is SHA-256(password) alone, so a token sniffed off plain-HTTP LAN traffic lets the
 * password be cracked offline. Creating it once (not per request) keeps tokens valid across
 * restarts; creating it lazily per request could race two requests into two different salts.
 */
internal fun ensureWebAuthSalt(filesDir: File) {
    if (loadWebAuthSalt(filesDir) == null) rotateWebAuthSalt(filesDir)
}
