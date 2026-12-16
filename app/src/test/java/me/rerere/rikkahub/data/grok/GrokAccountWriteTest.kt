package me.rerere.rikkahub.data.grok

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * P12, as for Gemini: picking a Grok account for a request advances the rotation in memory and
 * writes nothing, and a token refresh writes back only the token fields.
 */
class GrokAccountWriteTest {

    private class MemoryStore(var state: GrokAccountState) : GrokStateStore {
        var writes = 0
        override fun read() = state
        override fun write(state: GrokAccountState) {
            writes++
            this.state = state
        }
    }

    private fun account(id: String, expiresAt: Long) = GrokAccount(
        id = id, name = id, accessToken = "old", refreshToken = "r", expiresAt = expiresAt,
        tokenStatus = GrokTokenStatus.AVAILABLE,
    )

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `P12, picking a Grok account for a request writes nothing`() = runBlocking {
        val future = System.currentTimeMillis() + 3_600_000
        val store = MemoryStore(GrokAccountState(listOf(account("a", future), account("b", future))))
        val repository = GrokAccountRepository(store, OkHttpClient(), json)
        val picked = (1..3).map { repository.acquireAccount().id }
        assertEquals("it still rotates", listOf("a", "b", "a"), picked)
        assertEquals(0, store.writes)
    }

    @Test
    fun `P12, a Grok refresh keeps an enable switch flipped while it was on the wire`() = runBlocking {
        val store = MemoryStore(GrokAccountState(listOf(account("a", 0))))
        lateinit var repository: GrokAccountRepository
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            // He switches the account off while its token is being refreshed.
            runBlocking { repository.setEnabled("a", false) }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"access_token":"new","refresh_token":"r2","expires_in":3600}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        repository = GrokAccountRepository(store, client, json)
        repository.acquireAccount()
        val stored = store.state.accounts.single()
        assertEquals("new", stored.accessToken)
        assertEquals("r2", stored.refreshToken)
        assertFalse("his switch stays off", stored.enabled)
    }
}
