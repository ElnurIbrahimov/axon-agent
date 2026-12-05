package me.rerere.rikkahub.data.gemini

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Stop pressed while an account's token refreshes stays a stop: no other account is tried, no error is shown. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class GeminiAcquireCancellationTest {

    private class MemoryStore(var state: GeminiAccountState) : GeminiStateStore {
        override fun read() = state
        override fun write(state: GeminiAccountState) {
            this.state = state
        }
    }

    private fun expired(id: String) = GeminiAccount(
        id = id, name = id, projectId = "p", accessToken = "old", refreshToken = "r",
        expiresAt = 0, tokenStatus = GeminiTokenStatus.AVAILABLE,
    )

    @Test
    fun `stop during a token refresh cancels instead of trying the next account`() = runBlocking {
        val hits = AtomicInteger(0)
        val inCall = CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            hits.incrementAndGet()
            inCall.countDown()
            // The token endpoint hangs until the call is cancelled.
            Thread.sleep(10_000)
            chain.proceed(chain.request())
        }.build()
        val repository = GeminiAccountRepository(
            MemoryStore(GeminiAccountState(listOf(expired("a"), expired("b")))),
            client,
            Json { ignoreUnknownKeys = true },
        )
        val acquiring = async(Dispatchers.IO) { repository.acquireAccount() }
        inCall.await()
        acquiring.cancel()

        val error = withTimeout(5_000) { runCatching { acquiring.await() }.exceptionOrNull() }
        assertTrue("got $error", error is CancellationException)
        assertEquals(1, hits.get())
    }
}
