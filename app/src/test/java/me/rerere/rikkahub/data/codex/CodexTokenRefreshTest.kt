package me.rerere.rikkahub.data.codex

import android.app.Application
import java.util.Collections
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.AppScope
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Two Codex account problems:
 *  - acquireAccount held the account lock across the token refresh, so every request queued
 *    behind one slow token endpoint, even for an account that needed no refresh;
 *  - a 401 marked the account INVALID straight away. An access token can be refused before it
 *    expires; the refresh token was never tried and the user had to sign in again.
 */
// Robolectric: CodexProvider reads android.os.Build when it loads.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CodexTokenRefreshTest {

    private class MemoryStore(var state: CodexAccountState) : CodexStateStore {
        override fun read() = state
        override fun write(state: CodexAccountState) {
            this.state = state
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    private fun account(id: String, accessToken: String, expiresAt: Long) = CodexAccount(
        id = id,
        name = id,
        chatgptAccountId = "chatgpt-$id",
        accessToken = accessToken,
        refreshToken = "refresh-$id",
        expiresAt = expiresAt,
        tokenStatus = CodexTokenStatus.AVAILABLE,
    )

    private fun respond(chain: okhttp3.Interceptor.Chain, code: Int, body: String) = Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("test")
        .body(body.toResponseBody("application/json".toMediaType()))
        .build()

    @Test
    fun `a 401 refreshes the token and retries instead of invalidating the account`() = runBlocking {
        val modelCalls = Collections.synchronizedList(mutableListOf<String>())
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url.toString()
            when {
                url == CodexOAuthManager.TOKEN_URL ->
                    respond(chain, 200, """{"access_token":"new","refresh_token":"refresh-2","expires_in":3600}""")
                url.contains("/models") -> {
                    val auth = chain.request().header("Authorization").orEmpty()
                    modelCalls += auth
                    if (auth == "Bearer new") respond(chain, 200, """{"models":[]}""") else respond(chain, 401, "{}")
                }
                else -> respond(chain, 404, "{}")
            }
        }.build()
        val store = MemoryStore(CodexAccountState(listOf(account("a", "old", Long.MAX_VALUE))))
        val repository = CodexAccountRepository(store, client, json)

        CodexProvider(client, repository, json, AppScope()).listModels(ProviderSetting.Codex())

        assertEquals(listOf("Bearer old", "Bearer new"), modelCalls.toList())
        val stored = repository.accounts.value.single()
        assertEquals(CodexTokenStatus.AVAILABLE, stored.tokenStatus)
        assertEquals("new", stored.accessToken)
    }

    @Test
    fun `a slow refresh of one account does not hold up another`() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.toString() == CodexOAuthManager.TOKEN_URL) {
                Thread.sleep(1_500)
                respond(chain, 200, """{"access_token":"renewed","expires_in":3600}""")
            } else {
                respond(chain, 404, "{}")
            }
        }.build()
        val store = MemoryStore(
            CodexAccountState(
                listOf(
                    account("expired", "old", System.currentTimeMillis() - 1_000),
                    account("fresh", "ok", Long.MAX_VALUE),
                ),
            ),
        )
        val repository = CodexAccountRepository(store, client, json)

        val slow = async(Dispatchers.IO) { repository.acquireAccount() }
        delay(200)
        val started = System.currentTimeMillis()
        val other = async(Dispatchers.IO) { repository.acquireAccount() }.await()
        val waited = System.currentTimeMillis() - started

        assertEquals("fresh", other.id)
        assertTrue("waited ${waited}ms behind the other account's refresh", waited < 1_000)
        assertNotEquals("old", slow.await().accessToken)
    }

    @Test
    fun `a refresh cancelled while the token endpoint answers still stores the rotated token`() = runBlocking {
        // The endpoint rotates the refresh token as soon as it answers. A turn stopped during the
        // refresh used to drop the answer, leaving only the now-dead old refresh token.
        val reached = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.toString() == CodexOAuthManager.TOKEN_URL) {
                reached.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                respond(chain, 200, """{"access_token":"new","refresh_token":"refresh-rotated","expires_in":3600}""")
            } else {
                respond(chain, 404, "{}")
            }
        }.build()
        val store = MemoryStore(CodexAccountState(listOf(account("a", "old", System.currentTimeMillis() + 1_000))))
        val repository = CodexAccountRepository(store, client, json)

        val job = kotlinx.coroutines.GlobalScope.launch(Dispatchers.Default) { repository.acquireAccount() }
        assertTrue(reached.await(5, java.util.concurrent.TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        job.join()

        assertEquals("refresh-rotated", store.state.accounts.single().refreshToken)
        assertEquals("new", store.state.accounts.single().accessToken)
    }

    @Test
    fun `picking an account does not rewrite the credential file`() = runBlocking {
        var writes = 0
        val store = object : CodexStateStore {
            var state = CodexAccountState(listOf(account("a", "t-a", Long.MAX_VALUE), account("b", "t-b", Long.MAX_VALUE)))
            override fun read() = state
            override fun write(state: CodexAccountState) {
                writes++
                this.state = state
            }
        }
        val repository = CodexAccountRepository(store, OkHttpClient(), json)

        val picked = (1..4).map { repository.acquireAccount().id }

        assertEquals(listOf("a", "b", "a", "b"), picked)
        assertEquals(0, writes)
    }

    /** P12: a refresh writes back only the token fields, so a switch flipped while it ran stays. */
    @Test
    fun `P12, a refresh keeps an enable switch flipped while it was on the wire`() = runBlocking {
        val store = MemoryStore(CodexAccountState(listOf(account("a", "old", System.currentTimeMillis() - 1_000))))
        lateinit var repository: CodexAccountRepository
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.toString() == CodexOAuthManager.TOKEN_URL) {
                // He switches the account off while its token is being refreshed.
                runBlocking { repository.setEnabled("a", false) }
                respond(chain, 200, """{"access_token":"new","refresh_token":"refresh-2","expires_in":3600}""")
            } else {
                respond(chain, 404, "{}")
            }
        }.build()
        repository = CodexAccountRepository(store, client, json)
        repository.acquireAccount()
        val stored = store.state.accounts.single()
        assertEquals("new", stored.accessToken)
        assertEquals("refresh-2", stored.refreshToken)
        assertEquals("his switch stays off", false, stored.enabled)
    }
}
