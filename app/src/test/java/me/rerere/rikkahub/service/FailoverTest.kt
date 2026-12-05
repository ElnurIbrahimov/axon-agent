package me.rerere.rikkahub.service

import java.net.SocketTimeoutException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.Uuid
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.stream.PromptBlockedException
import me.rerere.ai.provider.stream.ProviderInterruptedException
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.ai.failoverAttemptNames
import me.rerere.rikkahub.data.ai.failoverReasonFor
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wire-up round - cross-provider failover: chain construction rules, the failure
 * classifier, and the "models tried" formatter.
 */
class FailoverTest {

    private fun model(id: Uuid, name: String): Model = Model(modelId = name.lowercase(), displayName = name, id = id)

    private fun settingsWith(providers: List<ProviderSetting>): Settings =
        Settings.dummy().copy(providers = providers)

    @Test
    fun `chain keeps primary first and filters unusable fallbacks`() {
        val primary = Uuid.random()
        val good = Uuid.random()
        val disabled = Uuid.random()
        val dangling = Uuid.random()
        val dup = primary
        val settings = settingsWith(
            listOf(
                ProviderSetting.OpenAI(enabled = true, models = listOf(model(primary, "P"), model(good, "G"), model(dup, "D"))),
                ProviderSetting.OpenAI(enabled = false, models = listOf(model(disabled, "X"))),
            )
        )
        val chain = buildFailoverChain(settings, Assistant(fallbackModelIds = listOf(good, dup, disabled, dangling)), primary)
        assertEquals(listOf(primary, good), chain)
    }

    @Test
    fun `chain is capped at four and tolerates a null primary`() {
        val ids = (1..6).map { Uuid.random() }
        val settings = settingsWith(
            listOf(ProviderSetting.OpenAI(enabled = true, models = ids.mapIndexed { i, id -> model(id, "M$i") }))
        )
        val capped = buildFailoverChain(settings, Assistant(fallbackModelIds = ids), ids.first())
        assertEquals(MAX_FAILOVER_CHAIN, capped.size)

        val noPrimary = buildFailoverChain(settings, Assistant(fallbackModelIds = listOf(ids[2])), null)
        assertEquals(listOf(ids[2]), noPrimary)
    }

    @Test
    fun `reason classifier maps transport and provider failures`() {
        assertNotNull("429", failoverReasonFor(HttpException("rate limited", 429)))
        assertNotNull("500", failoverReasonFor(HttpException("boom", 500)))
        assertNotNull("503", failoverReasonFor(HttpException("unavailable", 503)))
        assertNotNull("404", failoverReasonFor(HttpException("no model", 404)))
        assertNotNull("408", failoverReasonFor(HttpException("timeout", 408)))
        assertNotNull("timeout", failoverReasonFor(SocketTimeoutException("read timed out")))
        assertNotNull("context", failoverReasonFor(RuntimeException("maximum context length exceeded")))
        assertNotNull("wrapped", failoverReasonFor(RuntimeException("outer", HttpException("boom", 502))))

        assertNull("400", failoverReasonFor(HttpException("bad request", 400)))
        // 2026-10-22 ten-lens L01-2 - reversed: a rejected credential is deterministic for this
        // provider, not for a fallback that carries its own key (the failing key is parked).
        assertNotNull("401", failoverReasonFor(HttpException("unauthorized", 401)))
        assertNotNull("402", failoverReasonFor(HttpException("payment required", 402)))
        assertNotNull("403", failoverReasonFor(HttpException("forbidden", 403)))
        assertNull("plain", failoverReasonFor(RuntimeException("parse error")))
        assertNull("cancel", failoverReasonFor(CancellationException("stopped")))
    }

    @Test
    fun `prompt blocks stay eligible for the failover chain`() {
        // deep-10 02 - deterministic for the same provider (never retried in place), but a
        // different provider in the chain may answer the same content.
        assertEquals("prompt blocked", failoverReasonFor(PromptBlockedException("SAFETY")))
        assertEquals(
            "prompt blocked",
            failoverReasonFor(RuntimeException("wrapper", PromptBlockedException("BLOCKLIST"))),
        )
    }

    @Test
    fun `a reply the provider stopped fails over once its retries run out`() {
        assertEquals(
            "provider interrupted",
            failoverReasonFor(ProviderInterruptedException("insufficient_system_resource")),
        )
        assertEquals(
            "provider interrupted",
            failoverReasonFor(RuntimeException("wrapper", ProviderInterruptedException("aborted"))),
        )
    }

    @Test
    fun `a stopped reply that already has text is continued, not failed over`() {
        val failure = ProviderInterruptedException("insufficient_system_resource")
        val halfWritten = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("The first part of the answer")),
            stopReason = "failed",
        )
        // Failover runs first in handleMessageComplete but refuses a tail with answer text, so
        // the auto-continue on the failure path gets the reply.
        assertFalse(canFailoverFromTail(halfWritten))
        assertTrue(shouldAutoContinueAfterDrop(failure, halfWritten, mutableSetOf()))
        // Nothing written yet: failover may take it.
        assertTrue(canFailoverFromTail(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())))
    }

    @Test
    fun `attempt names format only when failover ran`() {
        val a = Uuid.random(); val b = Uuid.random(); val c = Uuid.random()
        val names = mapOf(a to "Alpha", b to "Bravo", c to "Charlie")
        val chain = listOf(a, b, c)

        assertNull("no failover -> no suffix", failoverAttemptNames(chain, 0) { names[it] })
        assertEquals("Alpha -> Bravo", failoverAttemptNames(chain, 1) { names[it] })
        assertEquals("Alpha -> Bravo -> Charlie", failoverAttemptNames(chain, 2) { names[it] })
        assertNull("blank names collapse", failoverAttemptNames(chain, 2) { "" })
        assertEquals("Bravo", failoverAttemptNames(chain, 2) { if (it == b) "Bravo" else null })
        assertTrue("bounded", (failoverAttemptNames(chain, 2) { "x".repeat(500) } ?: "").length <= 160)
    }
}
