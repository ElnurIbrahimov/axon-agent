package me.rerere.rikkahub.web

import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The unauthenticated login and pairing routes read their body through [receiveBoundedJson]:
 * Ktor's JSON converter read any body whole into memory, so one huge POST could run the app out
 * of memory without a token.
 */
class WebBodyLimitTest {

    @Serializable
    private data class Login(val password: String)

    private fun io.ktor.server.testing.ApplicationTestBuilder.app() {
        application {
            install(StatusPages) {
                exception<ApiException> { call, cause -> call.respond(cause.status, cause.message) }
            }
            routing {
                post("/api/auth/token") {
                    val body = call.receiveBoundedJson<Login>(AUTH_BODY_LIMIT_BYTES)
                    call.respondText("ok:${body.password}")
                }
            }
        }
    }

    @Test
    fun `a normal login body is read`() = testApplication {
        app()
        val response = client.post("/api/auth/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"password":"hunter2"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("ok:hunter2", response.bodyAsText())
    }

    @Test
    fun `a body over the limit is refused with 413`() = testApplication {
        app()
        val huge = """{"password":"${"a".repeat(64 * 1024)}"}"""
        val response = client.post("/api/auth/token") {
            contentType(ContentType.Application.Json)
            setBody(huge)
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    @Test
    fun `malformed json is a bad request, not a server error`() = testApplication {
        app()
        val response = client.post("/api/auth/token") {
            contentType(ContentType.Application.Json)
            setBody("not json")
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }
}
