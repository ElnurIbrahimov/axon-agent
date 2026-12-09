package me.rerere.rikkahub.room

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.ai.isOnDevice
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import kotlin.uuid.Uuid

/** The model a short background call runs on, its reasoning level, how long it may take and how much it may answer. */
data class RoomQuickModel(
    val model: Model,
    val provider: ProviderSetting,
    val reasoning: ReasoningLevel,
    val timeoutMs: Long,
    val maxTokens: Int,
)

/**
 * One kind of short call's limits: on the fast model; on a member's own model (often a slower one,
 * so more time); and on an own model that always thinks, whose thinking counts against the same
 * output limit (at a small limit its answer would come back empty every time).
 */
data class RoomQuickLimits(
    val fastTimeoutMs: Long,
    val ownTimeoutMs: Long,
    val tokens: Int,
    val thinkingTimeoutMs: Long,
    val thinkingTokens: Int,
)

/**
 * The fast model when one is set and on (at its own reasoning level); else [ownModelId], with no
 * reasoning and the own-model limits, unless that one runs on the phone (its engine holds the
 * member's chat, and a short call there would push it out). Null when neither can run. The room's
 * short calls share it: the router's read of whom a message is for ([RoomRouter]) and the
 * voice-and-role draft.
 */
fun roomQuickModel(settings: Settings, ownModelId: Uuid?, limits: RoomQuickLimits): RoomQuickModel? {
    fun usable(id: Uuid?): Pair<Model, ProviderSetting>? {
        val model = id?.let { settings.findModelById(it) } ?: return null
        val provider = model.findProvider(settings.providers)?.takeIf { it.enabled } ?: return null
        return model to provider
    }
    usable(settings.fastModelId)?.let { (model, provider) ->
        return RoomQuickModel(model, provider, settings.fastModelReasoningLevel, limits.fastTimeoutMs, limits.tokens)
    }
    usable(ownModelId)?.takeUnless { (_, provider) -> provider.isOnDevice() }?.let { (model, provider) ->
        return if (ModelAbility.REASONING in model.abilities) {
            RoomQuickModel(model, provider, ReasoningLevel.OFF, limits.thinkingTimeoutMs, limits.thinkingTokens)
        } else {
            RoomQuickModel(model, provider, ReasoningLevel.OFF, limits.ownTimeoutMs, limits.tokens)
        }
    }
    return null
}
