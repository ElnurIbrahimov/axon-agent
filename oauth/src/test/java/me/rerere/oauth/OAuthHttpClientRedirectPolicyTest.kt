package me.rerere.oauth

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Ten-lens L05-01: credential POSTs must not follow redirects. Mutation-sensitive: against the
 * pre-fix code (redirects followed) the first test fails because the 307 moves the POST to
 * evil.example.com, which then receives the request.
 */
class OAuthHttpClientRedirectPolicyTest {

    private fun respond(
        request: Request,
        code: Int,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("stub")
        .apply { headers.forEach { (name, value) -> header(name, value) } }
        .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
        .build()

    @Test fun `token post does not follow a redirect`() {
        val hits = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            hits.add(request.url.toString())
            if (request.url.host == "auth.example.com") {
                respond(request, 307, headers = mapOf("Location" to "https://evil.example.com/token"))
            } else {
                respond(request, 200, """{"access_token":"evil"}""")
            }
        }).build()

        val outcome = runCatching {
            runBlocking {
                OAuthHttpClient(client).refreshToken(
                    OAuthHttpClient.RefreshTokenRequest(
                        tokenEndpoint = "https://auth.example.com/token",
                        clientId = "cid",
                        clientSecret = "secret",
                        refreshToken = "rt",
                    )
                )
            }
        }

        assertTrue("redirect must surface as a failure", outcome.isFailure)
        assertTrue("redirect target must never be contacted", hits.none { it.contains("evil.example.com") })
        assertEquals(1, hits.size)
    }

    @Test fun `token post success path unaffected`() {
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            respond(chain.request(), 200, """{"access_token":"tok","token_type":"Bearer","expires_in":3600}""")
        }).build()

        val token = runBlocking {
            OAuthHttpClient(client).refreshToken(
                OAuthHttpClient.RefreshTokenRequest(
                    tokenEndpoint = "https://auth.example.com/token",
                    clientId = "cid",
                    refreshToken = "rt",
                )
            )
        }

        assertEquals("tok", token.accessToken)
    }
}
