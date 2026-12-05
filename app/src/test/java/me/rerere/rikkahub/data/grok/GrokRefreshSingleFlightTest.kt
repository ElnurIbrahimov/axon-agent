package me.rerere.rikkahub.data.grok

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * xAI rotates the refresh token on every refresh and refuses one that was already used. Two
 * requests that both found the token expiring both refreshed with the same refresh token; the
 * second was refused (invalid_grant) and could mark the account INVALID although the first had
 * just refreshed it.
 */
class GrokRefreshSingleFlightTest {

    private class MemoryStore(var state: GrokAccountState) : GrokStateStore {
        override fun read() = state
        override fun write(state: GrokAccountState) {
            this.state = state
        }
    }

    @Test
    fun `two refreshes at once spend the refresh token once and leave the account usable`() = runBlocking {
        // Like xAI: every refresh rotates the refresh token, and a token already used is refused.
        // A refresh takes a moment, so the two callers really overlap.
        val issued = AtomicInteger(1)
        val spent = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val reused = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (code, body) = if (request.url.toString() == GrokOAuthManager.TOKEN_URL) {
                val form = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
                val refreshToken = Regex("refresh_token=([^&]+)").find(form)!!.groupValues[1]
                if (!spent.add(refreshToken)) {
                    reused.incrementAndGet()
                    400 to """{"error":"invalid_grant"}"""
                } else {
                    Thread.sleep(300)
                    val n = issued.incrementAndGet()
                    200 to """{"access_token":"a$n","refresh_token":"r$n","expires_in":3600}"""
                }
            } else {
                500 to "{}"
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val account = GrokAccount(
            id = "acc",
            name = "Test",
            accessToken = "a1",
            refreshToken = "r1",
            expiresAt = System.currentTimeMillis() - 1_000,
        )
        val store = MemoryStore(GrokAccountState(accounts = listOf(account)))
        val repository = GrokAccountRepository(store, client, Json { ignoreUnknownKeys = true })

        listOf(
            async(Dispatchers.IO) { runCatching { repository.refreshAccount("acc") } },
            async(Dispatchers.IO) { runCatching { repository.refreshAccount("acc") } },
        ).awaitAll()

        val stored = repository.accounts.value.single()
        assertEquals(GrokTokenStatus.AVAILABLE, stored.tokenStatus)
        assertEquals("no refresh token may be sent twice", 0, reused.get())
    }

    @Test
    fun `a slow refresh of one account does not hold up another`() = runBlocking {
        // Audit 2026-10-18 P2.3.6 - the token network runs outside the account lock (this
        // replaces the source pin that checked the code's shape).
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (code, body) = if (request.url.toString() == GrokOAuthManager.TOKEN_URL) {
                Thread.sleep(1_500)
                200 to """{"access_token":"renewed","refresh_token":"r2","expires_in":3600}"""
            } else {
                500 to "{}"
            }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("test")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val now = System.currentTimeMillis()
        val store = MemoryStore(
            GrokAccountState(
                accounts = listOf(
                    GrokAccount(id = "expired", name = "e", accessToken = "old", refreshToken = "r1", expiresAt = now - 1_000),
                    GrokAccount(id = "fresh", name = "f", accessToken = "ok", refreshToken = "r9", expiresAt = now + 3_600_000),
                ),
            ),
        )
        val repository = GrokAccountRepository(store, client, Json { ignoreUnknownKeys = true })

        val slow = async(Dispatchers.IO) { repository.acquireAccount() }
        kotlinx.coroutines.delay(200)
        val started = System.currentTimeMillis()
        val other = async(Dispatchers.IO) { repository.acquireAccount() }.await()
        val waited = System.currentTimeMillis() - started

        assertEquals("fresh", other.id)
        org.junit.Assert.assertTrue("waited ${waited}ms behind the other account's refresh", waited < 1_000)
        assertEquals("renewed", slow.await().accessToken)
    }
}
