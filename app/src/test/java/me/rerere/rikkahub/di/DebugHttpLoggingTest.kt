package me.rerere.rikkahub.di

import me.rerere.rikkahub.data.ai.net.FilledSecrets
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Debug builds log every request's headers to logcat. Without redaction that printed each
 * provider key and sign-in token (Authorization, x-api-key, x-goog-api-key) in the clear.
 */
class DebugHttpLoggingTest {

    @Test
    fun `credentials never reach the debug log`() {
        val lines = mutableListOf<String>()
        val answer = Interceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Set-Cookie", "session=s3cr3t-cookie")
                .body("{}".toResponseBody())
                .build()
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(debugHttpLoggingInterceptor { lines += it })
            .addInterceptor(answer)
            .build()

        client.newCall(
            Request.Builder()
                .url("https://api.example.com/v1/models?key=AIzaSyQUERYKEY")
                .header("Authorization", "Bearer sk-live-SECRET")
                .header("x-api-key", "sk-ant-SECRET")
                .header("x-goog-api-key", "AIzaSyHEADERKEY")
                .build(),
        ).execute().close()

        val log = lines.joinToString("\n")
        assertTrue("the request is still logged:\n$log", log.contains("api.example.com"))
        listOf("sk-live-SECRET", "sk-ant-SECRET", "AIzaSyHEADERKEY", "AIzaSyQUERYKEY", "s3cr3t-cookie")
            .forEach { assertFalse("leaked $it:\n$log", log.contains(it)) }
    }

    @Test
    fun `a request carrying filled keys is not printed at all`() {
        // web_fetch's {{key:NAME}} values sit under any header or query name; the fixed redact
        // list can't know them, so a tagged request skips the debug log.
        val lines = mutableListOf<String>()
        val answer = Interceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{}".toResponseBody()).build()
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(debugHttpLoggingInterceptor { lines += it })
            .addInterceptor(answer)
            .build()

        client.newCall(
            Request.Builder()
                .url("https://api.example.com/v1/me?appid=owm-FILLED-VALUE")
                .header("X-Subscription-Token", "brave-FILLED-VALUE")
                .tag(FilledSecrets::class.java, FilledSecrets(mapOf("brave" to "brave-FILLED-VALUE")))
                .build(),
        ).execute().close()

        assertTrue("nothing about a keyed request is printed: $lines", lines.isEmpty())
    }
}
