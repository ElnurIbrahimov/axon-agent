package me.rerere.rikkahub.data.usage

import android.util.Log
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.OnDeviceChats
import me.rerere.rikkahub.data.ai.OnDeviceModelBusyException
import me.rerere.rikkahub.data.ai.cost.CostEngine
import me.rerere.rikkahub.data.ai.cost.CostTokens
import me.rerere.rikkahub.data.ai.isOnDevice

/**
 * A model call made outside a chat turn ([source]: "title", "research", "journal"...), booked in
 * the background ledger so the cost page counts it. Chat replies are not booked here: their usage
 * lives on the message.
 *
 * A call tagged with a [conversationId] also goes to [helperSpend], which adds it to that chat's
 * own budget (a room's daily cap counts its pick, relevance checks, standing, minutes, title and
 * extraction, not only the replies).
 *
 * An automatic call to an on-device model whose engine holds a chat is refused with
 * [OnDeviceModelBusyException]: it would push the chat's prompt out of memory (or load another
 * model over it), and the next chat turn would read the whole chat again. A call the owner
 * started himself ([userStarted]: an artifact edit, a panel answer) runs anyway; it costs the
 * chat only that re-read.
 */
internal suspend fun <T : ProviderSetting> Provider<T>.generateBackgroundText(
    source: String,
    conversationId: String? = null,
    providerSetting: T,
    messages: List<UIMessage>,
    params: TextGenerationParams,
    ledger: BackgroundUsageLedger? = BackgroundUsageLedger.current(),
    helperSpend: HelperSpendSink? = HelperSpend.sink,
    userStarted: Boolean = false,
): TextGenerationResult {
    if (!userStarted && providerSetting.isOnDevice() && OnDeviceChats.held(providerSetting)) {
        throw OnDeviceModelBusyException(source)
    }
    val result = try {
        generateText(providerSetting, messages, params)
    } catch (e: kotlinx.coroutines.CancellationException) {
        // A call cut by a timeout was still billed for the prompt it sent: book that much (an
        // estimate, about four characters a token) instead of nothing.
        val promptChars = messages.sumOf { it.toText().length }
        val estimate = TokenUsage(promptTokens = promptChars / 4)
        ledger?.record(source, conversationId, params.model.id.toString(), estimate)
        bookHelperSpend(helperSpend, source, conversationId, params.model, estimate, unpriced = providerSetting.isOnDevice())
        throw e
    }
    // DeepSeek bills by the hour the call ran (peak is twice off-peak).
    val usage = CostEngine.withDeepSeekHourCost(providerSetting, params.model, result.usage)
    // Keyed by the model's id, as chat messages are, so the cost page can find its price. A model on
    // the phone reports its usage too, so its tokens count toward the chat's limits.
    ledger?.recordNow(source, conversationId, params.model.id.toString(), usage)
    bookHelperSpend(helperSpend, source, conversationId, params.model, usage, unpriced = providerSetting.isOnDevice())
    return result
}

/** One helper call as a chat's budget counts it: its price (null when the model has none) and uncached tokens. */
internal data class HelperCost(val usd: Double?, val tokens: Long)

/** What one helper call cost, or null when the provider reported no usage at all. */
internal fun helperCostOf(model: Model, usage: TokenUsage?): HelperCost? {
    if (usage == null) return null
    val tokens = (usage.promptTokens.toLong() - usage.cachedTokens + usage.completionTokens).coerceAtLeast(0)
    val usd = CostEngine.estimate(
        CostTokens(
            promptTokens = usage.promptTokens.toLong(),
            completionTokens = usage.completionTokens.toLong(),
            cachedTokens = usage.cachedTokens.toLong(),
            cacheWriteTokens = usage.cacheWriteTokens.toLong(),
            cacheWrite1hTokens = usage.cacheWrite1hTokens.toLong(),
            providerReportedCostUsd = usage.cost ?: 0.0,
        ),
        model,
    )?.usd
    return HelperCost(usd, tokens)
}

/** Takes the helper calls booked against a chat. */
internal fun interface HelperSpendSink {
    fun add(conversationId: String, source: String, cost: HelperCost)
}

/**
 * Where helper calls tagged with a chat are summed into that chat's own budget. The chat service's
 * room half sets [sink] once (ChatRoomOrchestrator); null where none runs (plain unit tests).
 */
internal object HelperSpend {
    @Volatile
    var sink: HelperSpendSink? = null
}

/**
 * Best effort: a sink that fails never fails the call it books. An [unpriced] call (a model on the
 * phone, which costs nothing per token whatever price is listed for it) books its tokens only.
 */
private fun bookHelperSpend(
    sink: HelperSpendSink?,
    source: String,
    conversationId: String?,
    model: Model,
    usage: TokenUsage?,
    unpriced: Boolean = false,
) {
    if (sink == null || conversationId.isNullOrBlank()) return
    val cost = helperCostOf(model, usage)?.let { if (unpriced) it.copy(usd = null) else it } ?: return
    try {
        sink.add(conversationId, source, cost)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("BackgroundUsage", "could not add a $source call to its chat's spend", e)
    }
}
