package me.rerere.rikkahub.room

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * The room's short calls (the router's read, the voice-and-role draft) run on the fast model when
 * he set one, else on the member's own model with no reasoning, so a room without a fast model
 * still routes.
 */
class RoomQuickModelTest {

    private val fast = Model(modelId = "fast-model", displayName = "Fast")
    private val own = Model(modelId = "own-model", displayName = "Own")
    private val on = ProviderSetting.OpenAI(name = "On", models = listOf(fast, own))
    private val limits = RoomQuickLimits(fastTimeoutMs = 4_000L, ownTimeoutMs = 9_000L, tokens = 160, thinkingTimeoutMs = 20_000L, thinkingTokens = 1_500)

    @Test
    fun `a fast model he set runs the call at its own reasoning level and the fast limits`() {
        val settings = Settings(providers = listOf(on), fastModelId = fast.id, fastModelReasoningLevel = ReasoningLevel.LOW)
        val quick = roomQuickModel(settings, own.id, limits)!!
        assertEquals(fast.id, quick.model.id)
        assertEquals(on.id, quick.provider.id)
        assertEquals(ReasoningLevel.LOW, quick.reasoning)
        assertEquals(4_000L, quick.timeoutMs)
        assertEquals(160, quick.maxTokens)
    }

    @Test
    fun `no fast model - the member's own model, no reasoning, its own limits`() {
        // The default fast model id never resolves (nobody picked one).
        val settings = Settings(providers = listOf(on), fastModelId = Uuid.random(), fastModelReasoningLevel = ReasoningLevel.HIGH)
        val quick = roomQuickModel(settings, own.id, limits)!!
        assertEquals(own.id, quick.model.id)
        assertEquals(ReasoningLevel.OFF, quick.reasoning)
        assertEquals(9_000L, quick.timeoutMs)
        assertEquals(160, quick.maxTokens)
    }

    @Test
    fun `an own model that always thinks gets room for its thinking`() {
        val thinking = own.copy(abilities = listOf(ModelAbility.REASONING))
        val settings = Settings(providers = listOf(on.copy(models = listOf(fast, thinking))), fastModelId = Uuid.random())
        val quick = roomQuickModel(settings, thinking.id, limits)!!
        assertEquals(thinking.id, quick.model.id)
        assertEquals(ReasoningLevel.OFF, quick.reasoning)
        assertEquals(1_500, quick.maxTokens)
        assertEquals(20_000L, quick.timeoutMs)
    }

    @Test
    fun `a fast model on a provider that is off falls back to the own model`() {
        val off = ProviderSetting.OpenAI(name = "Off", enabled = false, models = listOf(fast))
        val ownOnly = ProviderSetting.OpenAI(name = "Own", models = listOf(own))
        val quick = roomQuickModel(Settings(providers = listOf(off, ownOnly), fastModelId = fast.id), own.id, limits)!!
        assertEquals(own.id, quick.model.id)
        assertEquals(ownOnly.id, quick.provider.id)
    }

    @Test
    fun `neither model can run - no call`() {
        assertNull(roomQuickModel(Settings(providers = listOf(on), fastModelId = Uuid.random()), Uuid.random(), limits))
        assertNull(roomQuickModel(Settings(providers = listOf(on), fastModelId = Uuid.random()), null, limits))
    }

    @Test
    fun `the router waits no longer on a member's own model than on the fast one`() {
        val settings = Settings(providers = listOf(on), fastModelId = Uuid.random())
        assertEquals(RoomRouter.TIMEOUT_MS, roomQuickModel(settings, own.id, RoomRouter.LIMITS)!!.timeoutMs)
        assertEquals(RoomRouter.TIMEOUT_MS, roomQuickModel(settings.copy(fastModelId = fast.id), own.id, RoomRouter.LIMITS)!!.timeoutMs)
    }
}
