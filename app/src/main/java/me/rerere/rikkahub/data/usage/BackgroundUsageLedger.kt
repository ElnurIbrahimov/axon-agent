package me.rerere.rikkahub.data.usage

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.rerere.ai.core.TokenUsage
import me.rerere.rikkahub.data.db.dao.BackgroundUsageDao
import me.rerere.rikkahub.data.db.entity.BackgroundUsageEntity
import java.time.LocalDate

/**
 * Books model calls made outside a chat turn so the cost page can count them. Best effort: a
 * failed write is logged and never fails the call it books.
 */
class BackgroundUsageLedger(private val dao: BackgroundUsageDao) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Books one call in the background, without holding up the caller. */
    fun record(source: String, conversationId: String?, modelId: String, usage: TokenUsage?) {
        scope.launch { recordNow(source, conversationId, modelId, usage) }
    }

    suspend fun recordNow(
        source: String,
        conversationId: String?,
        modelId: String,
        usage: TokenUsage?,
        day: String = LocalDate.now().toString(),
    ) {
        try {
            dao.add(
                BackgroundUsageEntity(
                    day = day,
                    source = source,
                    conversationId = conversationId.orEmpty(),
                    modelId = modelId,
                    calls = 1,
                    promptTokens = usage?.promptTokens ?: 0,
                    completionTokens = usage?.completionTokens ?: 0,
                    cachedTokens = usage?.cachedTokens ?: 0,
                    cacheWriteTokens = usage?.cacheWriteTokens ?: 0,
                    reportedCostUsd = usage?.cost ?: 0.0,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("BackgroundUsage", "could not book a $source call", e)
        }
    }

    companion object {
        /** The app's ledger, or null where Koin is not running (unit tests). */
        fun current(): BackgroundUsageLedger? =
            org.koin.core.context.GlobalContext.getOrNull()?.getOrNull<BackgroundUsageLedger>()
    }
}
