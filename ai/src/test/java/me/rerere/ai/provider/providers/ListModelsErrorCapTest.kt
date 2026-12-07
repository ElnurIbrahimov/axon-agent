package me.rerere.ai.provider.providers

import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A provider address that answers the model-list request with a large error page used to put
 * up to 2 MB of it into the settings toast. The failure text now carries only a small slice.
 */
class ListModelsErrorCapTest {

    private val errorPage = "<html><body>" + "gateway trouble ".repeat(100 * 1024 / 16) + "</body></html>"

    private fun client() = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(502).message("Bad Gateway")
            .body(errorPage.toResponseBody("text/html".toMediaType())).build()
    }.build()

    private fun failureOf(block: suspend () -> Unit): Throwable? = try {
        runBlocking { block() }
        null
    } catch (e: Throwable) {
        e
    }

    @Test
    fun `claude model list failure keeps the status and only a small slice of the body`() {
        val provider = ClaudeProvider(client())
        val setting = ProviderSetting.Claude(apiKey = "sk-ant-test", baseUrl = "https://gateway.example/v1")

        val error = failureOf { provider.listModels(setting) }

        val message = error?.message.orEmpty()
        assertTrue("got $error", message.contains("502"))
        assertTrue("message is ${message.length} chars", message.length < 5 * 1024)
        assertTrue(message.startsWith("Failed to get models:"))
    }

    @Test
    fun `openai model list failure keeps the status and only a small slice of the body`() {
        val provider = OpenAIProvider(client())
        val setting = ProviderSetting.OpenAI(apiKey = "sk-test", baseUrl = "https://gateway.example/v1")

        val error = failureOf { provider.listModels(setting) }

        val message = error?.message.orEmpty()
        assertTrue("got $error", message.contains("502"))
        assertTrue("message is ${message.length} chars", message.length < 5 * 1024)
        assertTrue(message.startsWith("Failed to get models:"))
    }
}
