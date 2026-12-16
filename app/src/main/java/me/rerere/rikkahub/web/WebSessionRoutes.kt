package me.rerere.rikkahub.web

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import java.io.File
import me.rerere.rikkahub.web.dto.WebSessionDto

/**
 * The session the caller's bearer token names, or null: no token, a token that does not verify,
 * or one minted before sessions existed. Only the Authorization header counts (the cookie is a
 * read credential for media).
 */
internal fun callerWebSessionId(call: ApplicationCall, password: String, filesDir: File): String? {
    val token = extractAccessToken(call.request.headers[HttpHeaders.Authorization], cookieToken = null)
        ?: return null
    return webJwtSessionId(effectiveWebAuthSecret(password, filesDir), token)
}

/**
 * `POST /auth/logout` - "Sign out" in a browser ends that browser's session only: its token stops
 * at the gate on the next request and its cookie expires, while every other signed-in browser keeps
 * working. "Sign out everywhere" stays `POST /auth/revoke` (it rotates the token salt). The browser
 * drops its own token whatever this answers.
 */
internal fun Route.webLogoutRoute(
    webSessions: WebSessions,
    filesDir: File,
    cookieFlags: String,
    passwordProvider: suspend () -> String,
) {
    post("/auth/logout") {
        callerWebSessionId(call, passwordProvider(), filesDir)?.let { webSessions.revoke(it) }
        call.response.header(
            HttpHeaders.SetCookie,
            "$WEB_ACCESS_COOKIE_NAME=; Path=/; Max-Age=0$cookieFlags",
        )
        call.respond(HttpStatusCode.OK, mapOf("status" to "signed_out"))
    }
}

/** The sessions list for a browser, with its own session marked so it can tell itself apart. */
internal fun List<WebSessions.Session>.toWebSessionDtos(callerSessionId: String?): List<WebSessionDto> =
    map { session ->
        WebSessionDto(
            id = session.id,
            name = session.name,
            createdAt = session.createdAt,
            lastSeenAt = session.lastSeenAt,
            current = session.id == callerSessionId,
        )
    }
