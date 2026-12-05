package me.rerere.rikkahub.data.grok

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * xAI can refuse an access token before it expires. One 401 marked the Grok account INVALID for
 * good; it now refreshes the token once and sends the request again, and the account becomes
 * INVALID only when the resent request is refused too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GrokUnauthorizedRefreshTest {

    private class MemoryStore(var state: GrokAccountState) : GrokStateStore {
        override fun read() = state
        override fun write(state: GrokAccountState) {
            this.state = state
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val reply =
        """{"id":"r","model":"grok-4","status":"completed","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Hi"}]}]}"""

    private fun respond(chain: okhttp3.Interceptor.Chain, code: Int, body: String) = Response.Builder()
        .request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
        .body(body.toResponseBody("application/json".toMediaType())).build()

    private fun run(refusedTokens: Set<String>): Pair<List<String>, MemoryStore> = runBlocking {
        val seenTokens = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.toString() == GrokOAuthManager.TOKEN_URL) {
                respond(chain, 200, """{"access_token":"new","refresh_token":"r2","expires_in":3600}""")
            } else {
                val token = chain.request().header("Authorization").orEmpty().removePrefix("Bearer ")
                seenTokens += token
                if (token in refusedTokens) respond(chain, 401, """{"error":"unauthorized"}""")
                else respond(chain, 200, reply)
            }
        }.build()
        val store = MemoryStore(
            GrokAccountState(
                accounts = listOf(
                    GrokAccount(
                        id = "acc", name = "A", accessToken = "old", refreshToken = "r1",
                        expiresAt = Long.MAX_VALUE, tokenStatus = GrokTokenStatus.AVAILABLE,
                    ),
                ),
            ),
        )
        val repository = GrokAccountRepository(store, client, json)
        runCatching {
            GrokProvider(client, repository, json).generateText(
                ProviderSetting.Grok(),
                listOf(UIMessage.user("hi")),
                TextGenerationParams(model = Model(modelId = "grok-4")),
            )
        }
        seenTokens to store
    }

    @Test
    fun `a refused token is refreshed once and the reply goes on`() {
        val (seenTokens, store) = run(refusedTokens = setOf("old"))

        assertEquals(listOf("old", "new"), seenTokens)
        val account = store.state.accounts.single()
        assertEquals(GrokTokenStatus.AVAILABLE, account.tokenStatus)
        assertEquals("new", account.accessToken)
    }

    @Test
    fun `a token refused again after the refresh marks the account invalid`() {
        val (seenTokens, store) = run(refusedTokens = setOf("old", "new"))

        assertEquals(listOf("old", "new"), seenTokens)
        assertEquals(GrokTokenStatus.INVALID, store.state.accounts.single().tokenStatus)
    }
}
