package me.rerere.rikkahub.data.gemini

import kotlinx.coroutines.flow.toList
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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Google can refuse an access token before it expires. One 401 marked the account INVALID for
 * good; it now refreshes the token once and sends the request again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GeminiUnauthorizedRefreshTest {

    private class MemoryStore(var state: GeminiAccountState) : GeminiStateStore {
        override fun read() = state
        override fun write(state: GeminiAccountState) {
            this.state = state
        }
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val reply = """data: {"response":{"candidates":[{"content":{"role":"model","parts":[{"text":"Hi"}]},"finishReason":"STOP"}]}}""" + "\n\n"

    private fun respond(chain: okhttp3.Interceptor.Chain, code: Int, body: String, type: String) = Response.Builder()
        .request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
        .body(body.toResponseBody(type.toMediaType())).build()

    @Test
    fun `a refused token is refreshed once and the reply goes on`() = runBlocking {
        val seenTokens = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString()
            if (url.startsWith(GeminiOAuthManager.TOKEN_URL)) {
                respond(chain, 200, """{"access_token":"new","expires_in":3600}""", "application/json")
            } else {
                val token = chain.request().header("Authorization").orEmpty().removePrefix("Bearer ")
                seenTokens += token
                if (token == "old") respond(chain, 401, """{"error":{"code":401,"status":"UNAUTHENTICATED"}}""", "application/json")
                else respond(chain, 200, reply, "text/event-stream")
            }
        }.build()
        val store = MemoryStore(
            GeminiAccountState(
                listOf(
                    GeminiAccount(
                        id = "acc", name = "A", projectId = "p", accessToken = "old", refreshToken = "r",
                        expiresAt = Long.MAX_VALUE, tokenStatus = GeminiTokenStatus.AVAILABLE,
                    ),
                ),
            ),
        )
        val repository = GeminiAccountRepository(store, client, json)

        GeminiProvider(client, repository, json).streamText(
            ProviderSetting.GeminiOAuth(),
            listOf(UIMessage.user("hi")),
            TextGenerationParams(model = Model(modelId = "gemini-2.5-flash")),
        ).toList()

        assertEquals(listOf("old", "new"), seenTokens.take(2))
        val account = store.state.accounts.single()
        assertEquals(GeminiTokenStatus.AVAILABLE, account.tokenStatus)
        assertTrue(account.accessToken == "new")
    }
}
