package me.rerere.rikkahub.web

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * W4 - the web API's failure answers, through a real Ktor application with the server's own
 * StatusPages setup. A request body that is not valid JSON for its route was answered 500: it is a
 * 400 now, raised where the body is decoded (`receiveBoundedJson` / `decodeBodyJson`). A decode
 * failure anywhere else is a server fault and stays a 500.
 */
class WebApiErrorResponsesTest {

    @Serializable
    private data class Rename(val title: String)

    private fun ApplicationTestBuilder.app() {
        application {
            install(ContentNegotiation) { json(JsonInstant) }
            install(StatusPages) { webApiErrorResponses() }
            routing {
                post("/bounded") {
                    call.respondText(call.receiveBoundedJson<Rename>(WEB_API_BODY_LIMIT_BYTES).title)
                }
                // How the MCP route reads its body: as text first (the phone approval is bound to
                // it), decoded afterwards.
                post("/read-then-decoded") {
                    call.respondText(decodeBodyJson<Rename>(call.receiveText()).title)
                }
                // A decode of something that is not the request: the server's own data broke.
                get("/stored-data-broken") {
                    call.respondText(JsonInstant.decodeFromString<Rename>("{broken").title)
                }
                get("/boom") { throw IllegalStateException("/data/user/0/secret/settings.db") }
                get("/missing") { throw NotFoundException("Conversation not found") }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.postJson(path: String, body: String) = client.post(path) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    @Test
    fun `a malformed body is a bad request`() = testApplication {
        app()
        val response = postJson("/bounded", "{not json")
        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("""{"error":"Malformed request body","code":400}""", response.bodyAsText())
    }

    @Test
    fun `a body of the wrong shape is a bad request`() = testApplication {
        app()
        assertEquals(HttpStatusCode.BadRequest, postJson("/bounded", """{"name":"x"}""").status)
        assertEquals(HttpStatusCode.OK, postJson("/bounded", """{"title":"ok"}""").status)
    }

    @Test
    fun `a body read as text and decoded afterwards is a bad request too`() = testApplication {
        app()
        assertEquals(HttpStatusCode.BadRequest, postJson("/read-then-decoded", "[1,").status)
        assertEquals(HttpStatusCode.OK, postJson("/read-then-decoded", """{"title":"ok"}""").status)
    }

    @Test
    fun `an oversized body is refused`() = testApplication {
        app()
        val huge = """{"title":"${"a".repeat(WEB_API_BODY_LIMIT_BYTES)}"}"""
        assertEquals(HttpStatusCode.PayloadTooLarge, postJson("/bounded", huge).status)
    }

    @Test
    fun `a decode failure that is not the request body stays a 500`() = testApplication {
        app()
        val response = client.get("/stored-data-broken")
        assertEquals(HttpStatusCode.InternalServerError, response.status)
        assertEquals("""{"error":"Internal server error","code":500}""", response.bodyAsText())
    }

    @Test
    fun `an unexpected failure is a 500 that does not echo its text`() = testApplication {
        app()
        val response = client.get("/boom")
        assertEquals(HttpStatusCode.InternalServerError, response.status)
        assertFalse(response.bodyAsText().contains("secret"))
    }

    @Test
    fun `an api exception keeps its status and message`() = testApplication {
        app()
        val response = client.get("/missing")
        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals("""{"error":"Conversation not found","code":404}""", response.bodyAsText())
    }
}
