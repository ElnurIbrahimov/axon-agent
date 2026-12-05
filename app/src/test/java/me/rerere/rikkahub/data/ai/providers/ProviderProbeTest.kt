package me.rerere.rikkahub.data.ai.providers

import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ProviderManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** "Connected" used to mean only that the model list answered, which many servers do without any key. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ProviderProbeTest {

    private val models = """{"object":"list","data":[{"id":"m1","object":"model"}]}"""

    private fun probeWith(answer: (Request) -> Pair<Int, String>): ProviderProbe {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val (code, body) = answer(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        return ProviderProbe(client, ProviderManager(client, RuntimeEnvironment.getApplication()))
    }

    private fun ProviderProbe.run(base: String, key: String = "sk-wrong") =
        runBlocking { probe("Gateway", listOf(base), key, listOf(ApiFormat.OPENAI)) }

    @Test
    fun `a server that lists its models without a key does not vouch for the key`() {
        val result = probeWith { 200 to models }.run("https://gw.example/v1")

        assertTrue(result is ProviderProbe.Result.Connected)
        assertEquals(false, (result as ProviderProbe.Result.Connected).keyVerified)
    }

    @Test
    fun `a server that refuses the list without a key has checked the key`() {
        val result = probeWith { req -> if (req.header("Authorization") == null) 401 to "" else 200 to models }
            .run("https://gw.example/v1")

        assertEquals(true, (result as ProviderProbe.Result.Connected).keyVerified)
    }

    @Test
    fun `OpenRouter's key endpoint tells a wrong key apart`() {
        val result = probeWith { req -> if (req.url.encodedPath.endsWith("/key")) 401 to "" else 200 to models }
            .run("https://openrouter.ai/api/v1")

        assertTrue("got $result", result is ProviderProbe.Result.KeyRejected)
    }

    @Test
    fun `a model list the app cannot read is reported, not hidden`() {
        val result = probeWith { req ->
            // The probe's own check passes; the provider's model list call gets a broken body.
            if (req.header("Authorization") == null) 401 to "" else 200 to """{"data": "not a list"}"""
        }.run("https://gw.example/v1")

        val connected = result as ProviderProbe.Result.Connected
        assertTrue(connected.models.isEmpty())
        assertTrue(connected.modelsError != null)
    }
}
