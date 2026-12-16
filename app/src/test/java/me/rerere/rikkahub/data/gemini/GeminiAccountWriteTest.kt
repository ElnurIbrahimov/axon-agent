package me.rerere.rikkahub.data.gemini

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P12: the account file is re-encrypted and fsynced only when an account changes, not on every
 * model request to advance the rotation; a token refresh writes back only the token fields; the
 * sign-in carries a PKCE challenge and its code exchange the verifier.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GeminiAccountWriteTest {

    private class MemoryStore(var state: GeminiAccountState) : GeminiStateStore {
        var writes = 0
        override fun read() = state
        override fun write(state: GeminiAccountState) {
            writes++
            this.state = state
        }
    }

    private fun account(id: String, expiresAt: Long) = GeminiAccount(
        id = id, name = id, projectId = "p", accessToken = "old", refreshToken = "r",
        expiresAt = expiresAt, tokenStatus = GeminiTokenStatus.AVAILABLE,
    )

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `P12, picking an account for a request writes nothing`() = runBlocking {
        val future = System.currentTimeMillis() + 3_600_000
        val store = MemoryStore(GeminiAccountState(listOf(account("a", future), account("b", future))))
        val repository = GeminiAccountRepository(store, OkHttpClient(), json)
        val picked = (1..3).map { repository.acquireAccount().id }
        assertEquals("it still rotates", listOf("a", "b", "a"), picked)
        assertEquals(0, store.writes)
    }

    @Test
    fun `P12, a refresh keeps an enable switch flipped while it was on the wire`() = runBlocking {
        val store = MemoryStore(GeminiAccountState(listOf(account("a", 0))))
        lateinit var repository: GeminiAccountRepository
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            // He switches the account off while its token is being refreshed.
            runBlocking { repository.setEnabled("a", false) }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"access_token":"new","expires_in":3600}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        repository = GeminiAccountRepository(store, client, json)
        repository.acquireAccount()
        val stored = store.state.accounts.single()
        assertEquals("new", stored.accessToken)
        assertFalse("his switch stays off", stored.enabled)
    }

    @Test
    fun `P12, sign-in sends a PKCE challenge and the exchange its verifier`() {
        // RFC 7636 appendix B.
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", geminiPkceChallenge(verifier))
        val query = geminiAuthorizeParameters("http://localhost:51121/oauth-callback", "s1", geminiPkceChallenge(verifier)).toMap()
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", query["code_challenge"])
        assertEquals("S256", query["code_challenge_method"])
        assertEquals("offline", query["access_type"])
        val form = Buffer().also { geminiTokenExchangeForm("c1", "http://localhost:51121/oauth-callback", verifier).writeTo(it) }.readUtf8()
        assertTrue(form, form.contains("code_verifier=$verifier"))
        assertTrue(form, form.contains("grant_type=authorization_code"))
    }
}
