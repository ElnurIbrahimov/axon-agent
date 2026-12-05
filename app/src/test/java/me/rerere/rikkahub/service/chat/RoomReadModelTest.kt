package me.rerere.rikkahub.service.chat

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * B2: the call after the lead runs on the fast model when he set one, else on the lead's own model
 * (no reasoning, more time), so a room without a fast model still reacts.
 */
class RoomReadModelTest {

    private val fast = Model(modelId = "fast-model", displayName = "Fast")
    private val lead = Model(modelId = "lead-model", displayName = "Lead")
    private val on = ProviderSetting.OpenAI(name = "On", models = listOf(fast, lead))

    @Test
    fun `a fast model he set runs the call at its own reasoning level`() {
        val settings = Settings(providers = listOf(on), fastModelId = fast.id, fastModelReasoningLevel = ReasoningLevel.LOW)
        val reader = roomReadModel(settings, leadModelId = lead.id)!!
        assertEquals(fast.id, reader.model.id)
        assertEquals(on.id, reader.provider.id)
        assertEquals(ReasoningLevel.LOW, reader.reasoning)
        assertEquals(8_000L, reader.timeoutMs)
        assertEquals(320, reader.maxTokens)
        // A fast model that thinks keeps the fast path's limits: its own reasoning level is his choice.
        val thinkingFast = fast.copy(abilities = listOf(ModelAbility.REASONING))
        val thinking = roomReadModel(settings.copy(providers = listOf(on.copy(models = listOf(thinkingFast, lead)))), lead.id)!!
        assertEquals(thinkingFast.id, thinking.model.id)
        assertEquals(8_000L, thinking.timeoutMs)
        assertEquals(320, thinking.maxTokens)
    }

    @Test
    fun `no fast model - the lead's own model, no reasoning, a longer wait`() {
        // The default fast model id never resolves (nobody picked one).
        val settings = Settings(providers = listOf(on), fastModelId = Uuid.random(), fastModelReasoningLevel = ReasoningLevel.HIGH)
        val reader = roomReadModel(settings, leadModelId = lead.id)!!
        assertEquals(lead.id, reader.model.id)
        assertEquals(ReasoningLevel.OFF, reader.reasoning)
        assertEquals(15_000L, reader.timeoutMs)
        assertEquals(320, reader.maxTokens)
        assertTrue(reader.timeoutMs > roomReadModel(settings.copy(fastModelId = fast.id), lead.id)!!.timeoutMs)
    }

    @Test
    fun `no fast model and a lead that always thinks - room for its thinking, and more time`() {
        // Gemini 2.5 Pro, OpenAI reasoning models, DeepSeek reasoner: thinking counts against the
        // output limit, so 320 tokens would leave the answer empty every round.
        val thinkingLead = lead.copy(abilities = listOf(ModelAbility.REASONING))
        val settings = Settings(providers = listOf(on.copy(models = listOf(fast, thinkingLead))), fastModelId = Uuid.random())
        val reader = roomReadModel(settings, leadModelId = thinkingLead.id)!!
        assertEquals(thinkingLead.id, reader.model.id)
        assertEquals(ReasoningLevel.OFF, reader.reasoning)
        assertEquals(3_000, reader.maxTokens)
        assertEquals(25_000L, reader.timeoutMs)
    }

    @Test
    fun `a fast model on a provider that is off falls back to the lead's model`() {
        val off = ProviderSetting.OpenAI(name = "Off", enabled = false, models = listOf(fast))
        val leadOnly = ProviderSetting.OpenAI(name = "Lead", models = listOf(lead))
        val reader = roomReadModel(Settings(providers = listOf(off, leadOnly), fastModelId = fast.id), leadModelId = lead.id)!!
        assertEquals(lead.id, reader.model.id)
        assertEquals(leadOnly.id, reader.provider.id)
    }

    @Test
    fun `neither model can run - no call`() {
        assertNull(roomReadModel(Settings(providers = listOf(on), fastModelId = Uuid.random()), leadModelId = Uuid.random()))
        assertNull(roomReadModel(Settings(providers = listOf(on), fastModelId = Uuid.random()), leadModelId = null))
    }
}
