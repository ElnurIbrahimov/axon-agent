package me.rerere.ai.core

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UsageTest {
    @Test
    fun `merge carries cost from the incoming chunk`() {
        val merged = (null as TokenUsage?).merge(
            TokenUsage(promptTokens = 10, completionTokens = 5, cost = 0.0012)
        )
        assertEquals(0.0012, merged.cost!!, 1e-9)
    }

    @Test
    fun `merge keeps prior cost when the incoming chunk has none`() {
        // Streaming: an early chunk reported cost; a later token-only delta must not wipe it.
        val merged = TokenUsage(cost = 0.0034).merge(TokenUsage(completionTokens = 3))
        assertEquals(0.0034, merged.cost!!, 1e-9)
    }

    @Test
    fun `merge prefers the newest cost`() {
        val merged = TokenUsage(cost = 0.001).merge(TokenUsage(cost = 0.002))
        assertEquals(0.002, merged.cost!!, 1e-9)
    }

    @Test
    fun `merge leaves cost null when neither side reports it`() {
        val merged = TokenUsage(promptTokens = 1).merge(TokenUsage(completionTokens = 1))
        assertNull(merged.cost)
    }

    @Test
    fun `merge preserves a provider-reported total`() {
        // Audit 2026-10-18 P2.3.5 - totals can include reasoning/audio tokens that the
        // prompt+completion split does not; never recompute them away.
        val merged = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 42)
            .merge(TokenUsage(promptTokens = 20, completionTokens = 5, totalTokens = 60))
        assertEquals(20, merged.promptTokens)
        assertEquals(5, merged.completionTokens)
        assertEquals(60, merged.totalTokens)
        // Incoming without a total keeps the previous provider total.
        val kept = TokenUsage(promptTokens = 10, completionTokens = 5, totalTokens = 42)
            .merge(TokenUsage(promptTokens = 20, completionTokens = 5))
        assertEquals(42, kept.totalTokens)
        // No provider total anywhere -> derived sum.
        val derived = (null as TokenUsage?).merge(TokenUsage(promptTokens = 7, completionTokens = 3))
        assertEquals(10, derived.totalTokens)
    }

    @Test
    fun `plus sums the steps but keeps only the latest request's prompt`() {
        val step1 = TokenUsage(promptTokens = 1_000, completionTokens = 50, totalTokens = 1_050)
        val step2 = TokenUsage(promptTokens = 1_400, completionTokens = 60, totalTokens = 1_460)
        val step3 = TokenUsage(promptTokens = 1_900, completionTokens = 70, totalTokens = 1_970)

        val turn = step1 + step2 + step3

        assertEquals(4_300, turn.promptTokens)
        assertEquals(180, turn.completionTokens)
        assertEquals(4_480, turn.totalTokens)
        assertEquals(1_900, turn.lastRequestPromptTokens)
    }

    @Test
    fun `plus keeps the last request when the later step reported no prompt`() {
        val turn = TokenUsage(promptTokens = 1_000) + TokenUsage(promptTokens = 1_400) +
            TokenUsage(completionTokens = 20)

        assertEquals(2_400, turn.promptTokens)
        assertEquals(1_400, turn.lastRequestPromptTokens)
    }

    @Test
    fun `merge drops a stamped last request once a fresh prompt is reported`() {
        // A resumed turn streams into a message that still carries the previous turn total.
        val stamped = TokenUsage(promptTokens = 4_300, lastRequestPromptTokens = 1_900)

        val fresh = stamped.merge(TokenUsage(promptTokens = 2_100))
        assertEquals(2_100, fresh.promptTokens)
        assertEquals(0, fresh.lastRequestPromptTokens)

        // A completion-only delta changes nothing about the prompt.
        assertEquals(1_900, stamped.merge(TokenUsage(completionTokens = 5)).lastRequestPromptTokens)
    }

    @Test
    fun `usage saved before the field existed still decodes`() {
        val old = Json.decodeFromString(
            TokenUsage.serializer(),
            """{"promptTokens":500,"completionTokens":20,"totalTokens":520}""",
        )

        assertEquals(500, old.promptTokens)
        assertEquals(0, old.lastRequestPromptTokens)
    }
}
