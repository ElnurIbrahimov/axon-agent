package me.rerere.rikkahub.data.gemini

import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Cloud Code Assist reports quota per model, but the account kept only the scarcest reading
 * across all of them: one exhausted model (say Pro) took the whole account out of the pool,
 * including for models with plenty of quota left.
 */
class GeminiPerModelQuotaTest {

    private val now = 1_700_000_000_000L
    private val reset = Instant.ofEpochMilli(now + 6 * 3600_000L).toString()

    private val usage = parseGeminiQuotaUsage(
        Json.parseToJsonElement(
            """
            {"models": {
              "gemini-3-pro-preview": {"quotaInfo": {"remainingFraction": 0, "resetTime": "$reset"}},
              "gemini-2.5-flash": {"quotaInfo": {"remainingFraction": 0.8, "resetTime": "$reset"}}
            }}
            """.trimIndent(),
        ).jsonObject,
        nowMillis = now,
    )

    private val account = GeminiAccount(
        id = "acc-1",
        name = "Account",
        projectId = "proj-1",
        accessToken = "token",
        refreshToken = "refresh",
        expiresAt = Long.MAX_VALUE,
        tokenStatus = GeminiTokenStatus.AVAILABLE,
        usage = usage,
    )

    @Test
    fun `an exhausted model does not take the account away from the others`() {
        assertTrue(account.isAvailable(model = "gemini-2.5-flash", nowMillis = now))
        assertFalse(account.isAvailable(model = "gemini-3-pro-preview", nowMillis = now))
        assertEquals(0, selectGeminiAccountIndex(listOf(account), startIndex = 0, model = "gemini-2.5-flash", nowMillis = now))
    }

    @Test
    fun `a model the quota report does not name is not gated`() {
        assertTrue(account.isAvailable(model = "gemini-new-model", nowMillis = now))
    }
}
