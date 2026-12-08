package me.rerere.rikkahub.ui.pages.stats

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.ai.cost.CostEngine
import me.rerere.rikkahub.data.ai.cost.CostEstimate
import me.rerere.rikkahub.data.ai.cost.CostTokens
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.MessageCostBucket
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.dao.getMessageStats
import me.rerere.rikkahub.data.db.dao.messageCostBuckets
import me.rerere.rikkahub.data.db.dao.messageCountPerDay
import me.rerere.rikkahub.data.db.dao.messageTokenStats
import me.rerere.rikkahub.data.datastore.SettingsStore
import java.time.DateTimeException
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import kotlin.uuid.Uuid

data class DailyCost(
    val day: LocalDate,
    val usd: Double,
    val estimated: Boolean,
)

data class ModelSpend(
    /** Null when the usage carries no model id; the page names it in his language. */
    val modelName: String?,
    val usd: Double?,
    val estimated: Boolean,
    val totalTokens: Long,
)

data class ConversationSpend(
    val conversationId: String,
    val title: String?,
    val usd: Double,
    val estimated: Boolean,
    val totalTokens: Long,
)

/** A total plus how much of the window could not be priced at all. */
/** What one kind of background work (titles, research, the journal...) cost. */
data class BackgroundSpend(
    val source: String,
    val calls: Int,
    val usd: Double?,
    val estimated: Boolean,
    val totalTokens: Long,
)

/**
 * Background ledger rows as cost buckets, so calls made outside a chat turn count in every total
 * like chat messages do. A call that belongs to no chat has no conversation.
 */
internal fun backgroundBuckets(rows: List<me.rerere.rikkahub.data.db.entity.BackgroundUsageEntity>): List<MessageCostBucket> =
    rows.map { row ->
        MessageCostBucket(
            day = row.day,
            conversationId = row.conversationId.ifEmpty { null },
            modelId = row.modelId,
            promptTokens = row.promptTokens.toLong(),
            completionTokens = row.completionTokens.toLong(),
            cachedTokens = row.cachedTokens.toLong(),
            cacheWriteTokens = row.cacheWriteTokens.toLong(),
            reportedCostUsd = row.reportedCostUsd,
        )
    }

/** Calls, tokens and cost per kind of background work, the most expensive first. */
internal fun backgroundSpendBySource(
    rows: List<me.rerere.rikkahub.data.db.entity.BackgroundUsageEntity>,
    modelFor: (String?) -> Model?,
): List<BackgroundSpend> = rows.groupBy { it.source }.map { (source, list) ->
    val estimates = list.map { row ->
        CostEngine.estimate(
            tokens = CostTokens(
                promptTokens = row.promptTokens.toLong(),
                completionTokens = row.completionTokens.toLong(),
                cachedTokens = row.cachedTokens.toLong(),
                cacheWriteTokens = row.cacheWriteTokens.toLong(),
                providerReportedCostUsd = row.reportedCostUsd,
            ),
            model = modelFor(row.modelId),
        )
    }
    val priced = estimates.mapNotNull { it?.usd }
    BackgroundSpend(
        source = source,
        calls = list.sumOf { it.calls },
        usd = priced.takeIf { it.isNotEmpty() }?.sum(),
        estimated = estimates.any { it?.estimated == true },
        totalTokens = list.sumOf { it.promptTokens.toLong() + it.completionTokens.toLong() },
    )
}.sortedWith(compareByDescending<BackgroundSpend> { it.usd ?: -1.0 }.thenByDescending { it.totalTokens })

internal data class CostTotal(
    val usd: Double?,
    val estimated: Boolean,
    val unpricedBuckets: Int,
)

internal fun costTotalOf(
    region: List<Pair<MessageCostBucket, CostEstimate?>>,
): CostTotal {
    val priced = region.mapNotNull { it.second?.usd }
    return CostTotal(
        usd = if (priced.isEmpty()) null else priced.sum(),
        estimated = region.any { it.second?.estimated == true },
        unpricedBuckets = region.count { it.second?.usd == null },
    )
}

data class AppStats(
    val isLoading: Boolean = true,
    val totalConversations: Int = 0,
    val totalMessages: Int = 0,
    val totalPromptTokens: Long = 0L,
    val totalCompletionTokens: Long = 0L,
    val totalCachedTokens: Long = 0L,
    val conversationsPerDay: Map<LocalDate, Int> = emptyMap(),
    val launchCount: Int = 0,
    // SOTA round - provider health rows (7-day window; empty = no samples yet).
    val providerHealth: List<me.rerere.rikkahub.data.ai.telemetry.ProviderHealthRow> = emptyList(),
    // ---- cost (USD; null = nothing priceable recorded) ----
    val costToday: Double? = null,
    val costMonth: Double? = null,
    val costAllTime: Double? = null,
    /** True when any included bucket needed a fallback price (cached at input rate). */
    val costEstimated: Boolean = false,
    /**
     * Usage rows whose model no longer resolves to a priced catalog entry.
     * They are not part of the USD sums (there is no price to use), so the totals are
     * partial by exactly this many rows; the card says so instead of silently dropping them.
     */
    val costUnpricedBuckets: Int = 0,
    /** Last 30 days, oldest first; zero-cost days included for a continuous chart. */
    val costPerDay: List<DailyCost> = emptyList(),
    val topModels: List<ModelSpend> = emptyList(),
    val topConversations: List<ConversationSpend> = emptyList(),
    /** Calls made outside a chat turn, per kind; also counted in the totals above. */
    val backgroundBySource: List<BackgroundSpend> = emptyList(),
    /** Wire-up round - estimated cache savings (cached tokens priced at input minus cached). Null = unknown. */
    val cacheSavedUsd: Double? = null,
    /** The numbers of the last visit, shown while the stored messages are read again. */
    val refreshing: Boolean = false,
)

private const val TAG = "StatsVM"
private const val ALL_TIME_START_DAY = "1970-01-01"
private const val SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000

// 热力图起始日期（52 周前的周日），格式 "yyyy-MM-dd" 直接与 JSON 中的 LocalDateTime 前缀比较
private fun activityMapStart(today: LocalDate): String =
    today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY)).minusWeeks(52).toString()

private fun parseDay(day: String): LocalDate? = try {
    LocalDate.parse(day)
} catch (e: DateTimeException) {
    Log.w(TAG, "stats: unreadable day $day", e)
    null
}

private fun uuidOrNull(raw: String): Uuid? = try {
    Uuid.parse(raw)
} catch (e: IllegalArgumentException) {
    Log.d(TAG, "stats: usage with a model id that is not a UUID: $raw")
    null
}

class StatsVM(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val settingsStore: SettingsStore,
    private val providerTelemetryDao: me.rerere.rikkahub.data.db.dao.ProviderTelemetryDao,
    private val backgroundUsageDao: me.rerere.rikkahub.data.db.dao.BackgroundUsageDao,
    private val database: AppDatabase,
) : ViewModel() {

    private val _stats = MutableStateFlow(AppStats())
    val stats = _stats.asStateFlow()

    /** Load failure flag; [retry] re-runs the whole aggregation. */
    private val _error = MutableStateFlow(false)
    val error = _error.asStateFlow()

    init {
        // The last visit's numbers come up at once; the load below replaces them.
        StatsMemory.lastShown?.let { last ->
            val current = StatsMemory.messages.isCurrent(activityMapStart(LocalDate.now()))
            _stats.value = last.copy(refreshing = !current)
        }
        viewModelScope.launch { loadStats() }
    }

    /** Re-run after a failed load. */
    fun retry() {
        if (!_error.value) return
        _error.value = false
        _stats.value = AppStats()
        viewModelScope.launch { loadStats() }
    }

    private suspend fun loadStats() {
        try {
            loadStatsInternal()
        } catch (t: Throwable) {
            // An exception used to kill the init coroutine and leave the
            // screen spinning forever (isLoading stayed true).
            Log.e(TAG, "stats load failed", t)
            _error.value = true
            _stats.value = AppStats(isLoading = false)
        }
    }

    private suspend fun loadStatsInternal() {
        delay(50)

        val today = LocalDate.now()
        val startDate = activityMapStart(today)

        // One pass over every stored message feeds the totals, the activity map and the cost
        // buckets. It is the slow part of the page, so it runs again only after a chat changed.
        val messageRows = withContext(Dispatchers.IO) {
            StatsMemory.messages.watch(database)
            StatsMemory.messages.rows(startDate) {
                messageNodeDAO.getMessageStats(activitySince = startDate, costSince = ALL_TIME_START_DAY)
            }
        }

        // 基于用户消息的 createdAt 统计每日活跃消息数，≤371 天
        val conversationsPerDay = messageCountPerDay(messageRows)
            .mapNotNull { entry -> parseDay(entry.day)?.let { day -> day to entry.count } }
            .toMap()

        val totalConversations = conversationDAO.countAll()

        val tokenStats = messageTokenStats(messageRows)

        // settingsFlowRaw.first() instead of settingsFlow.value: the
        // latter is a MutableStateFlow seeded with Settings.dummy() until the disk load
        // lands, so a cold-start visit read the placeholder (launchCount 0, no provider
        // models to price with).
        val settings = settingsStore.settingsFlowRaw.first()
        val launchCount = settings.launchCount

        // ---- cost ----
        val modelsById = settings.providers.flatMap { provider -> provider.models }
            .associateBy { model -> model.id.toString() }
        fun modelFor(id: String?): Model? = id
            ?.let(::uuidOrNull)
            ?.let { uuid -> modelsById[uuid.toString()] }

        // Background calls (titles, research, the journal...) count like chat messages.
        val backgroundRows = withContext(Dispatchers.IO) {
            try {
                backgroundUsageDao.all()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "background usage unreadable", e)
                emptyList()
            }
        }
        val costBuckets = messageCostBuckets(messageRows) + backgroundBuckets(backgroundRows)
        val estimates: List<Pair<MessageCostBucket, CostEstimate?>> = costBuckets.map { bucket ->
            bucket to CostEngine.estimate(
                tokens = CostTokens(
                    promptTokens = bucket.promptTokens,
                    completionTokens = bucket.completionTokens,
                    cachedTokens = bucket.cachedTokens,
                    cacheWriteTokens = bucket.cacheWriteTokens,
                    cacheWrite1hTokens = bucket.cacheWrite1hTokens,
                    providerReportedCostUsd = bucket.reportedCostUsd,
                ),
                model = modelFor(bucket.modelId),
            )
        }

        val monthStart = today.withDayOfMonth(1).toString()
        val monthTotal = costTotalOf(estimates.filter { (bucket, _) -> (bucket.day ?: "") >= monthStart })
        val allTimeTotal = costTotalOf(estimates)
        val monthUsd = monthTotal.usd
        val monthEstimated = monthTotal.estimated
        val allTimeUsd = allTimeTotal.usd
        val allTimeEstimated = allTimeTotal.estimated

        val thirtyDayStart = today.minusDays(29).toString()
        val byDay = estimates
            .filter { (bucket, _) -> (bucket.day ?: "") >= thirtyDayStart }
            .groupBy { it.first.day }
        val costPerDay = (29 downTo 0).map { offset ->
            val day = today.minusDays(offset.toLong())
            val dayEstimates = byDay[day.toString()].orEmpty().mapNotNull { it.second?.usd }
            DailyCost(
                day = day,
                usd = dayEstimates.sum(),
                estimated = byDay[day.toString()].orEmpty().any { it.second?.estimated == true },
            )
        }
        val todayUsd = costPerDay.lastOrNull()?.takeIf { estimates.any { (bucket, _) -> bucket.day == today.toString() } }?.usd

        val topModels = estimates
            .groupBy { it.first.modelId }
            .map { (id, list) ->
                val priced = list.mapNotNull { it.second?.usd }
                val model = modelFor(id)
                ModelSpend(
                    modelName = model?.displayName?.ifBlank { model.modelId } ?: id,
                    usd = priced.takeIf { it.isNotEmpty() }?.sum(),
                    estimated = list.any { it.second?.estimated == true },
                    totalTokens = list.sumOf { (bucket, _) -> bucket.promptTokens + bucket.completionTokens },
                )
            }
            .sortedWith(compareByDescending<ModelSpend> { it.usd ?: -1.0 }.thenByDescending { it.totalTokens })
            .take(10)

        val conversationSpends = estimates
            .groupBy { it.first.conversationId }
            .mapNotNull { (conversationId, list) ->
                if (conversationId == null) return@mapNotNull null
                val priced = list.mapNotNull { it.second?.usd }
                if (priced.isEmpty()) return@mapNotNull null
                ConversationSpend(
                    conversationId = conversationId,
                    title = null,
                    usd = priced.sum(),
                    estimated = list.any { it.second?.estimated == true },
                    totalTokens = list.sumOf { (bucket, _) -> bucket.promptTokens + bucket.completionTokens },
                )
            }
            .sortedByDescending { it.usd }
            .take(10)
        val titles = withContext(Dispatchers.IO) {
            if (conversationSpends.isEmpty()) emptyMap()
            else conversationDAO.getTitlesByIds(conversationSpends.map { it.conversationId })
                .associate { row -> row.id to row.title }
        }
        val topConversations = conversationSpends.map { spend ->
            spend.copy(title = titles[spend.conversationId])
        }

        // Wire-up round - cache savings: only counted where both prices are known.
        val cacheSavedUsd = costBuckets
            .mapNotNull { bucket ->
                CostEngine.cacheSavingsUsd(
                    tokens = CostTokens(
                    cachedTokens = bucket.cachedTokens,
                    cacheWriteTokens = bucket.cacheWriteTokens,
                    cacheWrite1hTokens = bucket.cacheWrite1hTokens,
                ),
                    model = modelFor(bucket.modelId),
                )
            }
            .takeIf { it.isNotEmpty() }
            ?.sum()

        // SOTA round - provider health: TTFT / outcome samples recorded per chat attempt.
        val providerHealth = withContext(Dispatchers.IO) {
            try {
                me.rerere.rikkahub.data.ai.telemetry.computeProviderHealth(
                    providerTelemetryDao.since(System.currentTimeMillis() - SEVEN_DAYS_MS)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "provider health unreadable", e)
                emptyList()
            }
        }

        val loaded = AppStats(
            isLoading = false,
            totalConversations = totalConversations,
            totalMessages = tokenStats.totalMessages,
            totalPromptTokens = tokenStats.promptTokens,
            totalCompletionTokens = tokenStats.completionTokens,
            totalCachedTokens = tokenStats.cachedTokens,
            conversationsPerDay = conversationsPerDay,
            launchCount = launchCount,
            costToday = todayUsd,
            costMonth = monthUsd,
            costAllTime = allTimeUsd,
            costEstimated = monthEstimated || allTimeEstimated,
            costUnpricedBuckets = allTimeTotal.unpricedBuckets,
            costPerDay = costPerDay,
            topModels = topModels,
            topConversations = topConversations,
            backgroundBySource = backgroundSpendBySource(backgroundRows, ::modelFor),
            cacheSavedUsd = cacheSavedUsd,
            providerHealth = providerHealth,
        )
        StatsMemory.lastShown = loaded
        _stats.value = loaded
    }
}
