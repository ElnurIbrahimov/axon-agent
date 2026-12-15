package me.rerere.rikkahub.data.ai.mcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P5: the authorization server rotates the refresh token when it answers. Stop pressed between
 * that answer and the settings write used to lose the new token, so the next refresh sent the old
 * one and the server went to "Needs authorization". The write now always follows the answer.
 */
class McpOAuthRefreshPersistTest {

    @Test
    fun `P5, a refresh Stop lands on still writes the rotated token`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val persisted = CompletableDeferred<String>()
        val refreshing = launch(Dispatchers.Default) {
            refreshThenPersist<String>(
                refresh = {
                    started.complete(Unit)
                    // The token endpoint is answering.
                    answer.await()
                    "rotated-refresh-token"
                },
                persist = { token ->
                    yield()
                    persisted.complete(token)
                },
            )
        }
        started.await()
        refreshing.cancel()
        answer.complete(Unit)
        refreshing.join()
        assertEquals("rotated-refresh-token", withTimeout(2_000) { persisted.await() })
    }
}
