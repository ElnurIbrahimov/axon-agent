package me.rerere.rikkahub.ui.pages.stats

import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.Cpu
import me.rerere.hugeicons.stroke.Message01
import me.rerere.hugeicons.stroke.Rocket01
import me.rerere.hugeicons.stroke.Zap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.cost.CostEngine
import me.rerere.rikkahub.ui.components.ui.AppBarChart
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppHeatmap
import me.rerere.rikkahub.ui.components.ui.AppHeatmapLegend
import me.rerere.rikkahub.ui.components.ui.SkeletonList
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

@Composable
fun StatsPage(vm: StatsVM = koinViewModel()) {
    val stats by vm.stats.collectAsStateWithLifecycle()
    val loadFailed by vm.error.collectAsStateWithLifecycle()

    AppPage(title = stringResource(R.string.stats_page_title)) { padding ->
        if (loadFailed) {
            // A failed load shows an error + retry instead of a stuck spinner.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.stats_load_failed))
                    AppQuietButton(onClick = { vm.retry() }) {
                        Text(stringResource(R.string.retry_load))
                    }
                }
            }
        } else if (stats.isLoading) {
            SkeletonList(modifier = Modifier.fillMaxSize().padding(padding))
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = padding + PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // The last visit's numbers stay readable while the stored messages are read again.
                if (stats.refreshing) {
                    item {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                item {
                    HeatmapCard(
                        conversationsPerDay = stats.conversationsPerDay,
                    )
                }
                item {
                    StatsGrid(
                        stats = stats,
                    )
                }
                item {
                    CostSummaryCard(
                        stats = stats,
                    )
                }
                item {
                    CostChartCard(
                        costPerDay = stats.costPerDay,
                    )
                }
                item {
                    TopModelsCard(
                        models = stats.topModels,
                    )
                }
                item {
                    TopConversationsCard(
                        conversations = stats.topConversations,
                    )
                }
                item {
                    BackgroundSpendCard(spend = stats.backgroundBySource)
                }
                if (stats.providerHealth.isNotEmpty()) {
                    item {
                        ProviderHealthCard(
                            rows = stats.providerHealth,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HeatmapCard(conversationsPerDay: Map<LocalDate, Int>, modifier: Modifier = Modifier) {
    val locale = LocalConfiguration.current.locales[0]
    val dayLabels = listOf(
        "",
        stringResource(R.string.stats_page_dow_mon),
        "",
        stringResource(R.string.stats_page_dow_wed),
        "",
        stringResource(R.string.stats_page_dow_fri),
        "",
    )
    AppCard(modifier = modifier.fillMaxWidth()) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.stats_page_heatmap_title), style = MaterialTheme.typography.titleMedium)
            AppHeatmap(
                countsPerDay = conversationsPerDay,
                dayLabels = dayLabels,
                monthLabel = { date ->
                    if (date.monthValue == 1) date.year.toString() else date.month.getDisplayName(TextStyle.SHORT, locale)
                },
            )
            AppHeatmapLegend(
                less = stringResource(R.string.stats_page_heatmap_less),
                more = stringResource(R.string.stats_page_heatmap_more),
            )
        }
    }
}

@Composable
private fun StatsGrid(stats: AppStats, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            StatCard(
                modifier = Modifier.weight(1f),
                icon = HugeIcons.ChartColumn,
                label = stringResource(R.string.stats_page_total_conversations),
                value = formatCount(stats.totalConversations.toLong()),
            )
            StatCard(
                modifier = Modifier.weight(1f),
                icon = HugeIcons.Message01,
                label = stringResource(R.string.stats_page_total_messages),
                value = formatCount(stats.totalMessages.toLong()),
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            StatCard(
                modifier = Modifier.weight(1f),
                icon = HugeIcons.Cpu,
                label = stringResource(R.string.stats_page_input_tokens),
                value = formatTokens(stats.totalPromptTokens),
            )
            StatCard(
                modifier = Modifier.weight(1f),
                icon = HugeIcons.Cpu,
                label = stringResource(R.string.stats_page_output_tokens),
                value = formatTokens(stats.totalCompletionTokens),
            )
        }
        if (stats.totalCachedTokens > 0) {
            StatCard(
                modifier = Modifier.fillMaxWidth(),
                icon = HugeIcons.Zap,
                label = stringResource(R.string.stats_page_cached_tokens),
                value = formatTokens(stats.totalCachedTokens),
            )
            // Input tokens already include the cached ones, so the rate is the share of input
            // served from cache. Surfacing it (issue #23) is what lets a user tell an unstable
            // prompt prefix apart from an inherently expensive workload.
            if (stats.totalPromptTokens > 0) {
                val hit = stats.totalCachedTokens.coerceAtMost(stats.totalPromptTokens)
                StatCard(
                    modifier = Modifier.fillMaxWidth(),
                    icon = HugeIcons.Zap,
                    label = stringResource(R.string.stats_page_cache_hit_rate),
                    value = "${hit * 100 / stats.totalPromptTokens}%",
                )
            }
        }
        StatCard(
            modifier = Modifier.fillMaxWidth(),
            icon = HugeIcons.Rocket01,
            label = stringResource(R.string.stats_page_launch_count),
            value = formatCount(stats.launchCount.toLong()),
        )
    }
}

@Composable
private fun StatCard(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    label: String,
    value: String,
) {
    AppCard(modifier = modifier) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = value,
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// Compact unit suffixes are locale-neutral, so format with an explicit
// Locale: default-locale formatting rendered "1,5M" in comma-decimal locales.
private fun formatCount(count: Long): String = when {
    count >= 1_000_000 -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
    count >= 1_000 -> String.format(Locale.US, "%.1fK", count / 1_000.0)
    else -> count.toString()
}

private fun formatTokens(count: Long): String = when {
    count >= 1_000_000_000 -> String.format(Locale.US, "%.2fB", count / 1_000_000_000.0)
    count >= 1_000_000 -> String.format(Locale.US, "%.2fM", count / 1_000_000.0)
    count >= 1_000 -> String.format(Locale.US, "%.1fK", count / 1_000.0)
    else -> count.toString()
}


@Composable
private fun CostSummaryCard(stats: AppStats, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
        CostStatCard(
            modifier = Modifier.weight(1f),
            label = stringResource(R.string.stats_page_cost_today),
            usd = stats.costToday,
            estimated = stats.costEstimated,
        )
        CostStatCard(
            modifier = Modifier.weight(1f),
            label = stringResource(R.string.stats_page_cost_month),
            usd = stats.costMonth,
            estimated = stats.costEstimated,
        )
        CostStatCard(
            modifier = Modifier.weight(1f),
            label = stringResource(R.string.stats_page_cost_all_time),
            usd = stats.costAllTime,
            estimated = stats.costEstimated,
        )
        }
        // The USD sums cannot include a row whose model has no price. Say so
        // instead of letting a deleted model silently shrink the total (it is still counted in
        // tokens and in the per-model list).
        if (stats.costUnpricedBuckets > 0) {
            Text(
                text = stringResource(R.string.stats_page_cost_unpriced, stats.costUnpricedBuckets),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Wire-up round - cache savings line; hidden entirely when no bucket is priceable.
        if (stats.cacheSavedUsd != null) {
            CostStatCard(
                modifier = Modifier.fillMaxWidth(),
                label = stringResource(R.string.stats_page_cost_cache_saved),
                usd = stats.cacheSavedUsd,
                estimated = false,
            )
        }
    }
}

@Composable
private fun CostStatCard(
    modifier: Modifier = Modifier,
    label: String,
    usd: Double?,
    estimated: Boolean,
) {
    AppCard(modifier = modifier) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = HugeIcons.ChartColumn,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            if (usd == null) {
                Text(
                    text = stringResource(R.string.stats_page_no_data),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Text(
                    text = formatUsdLabel(usd, estimated),
                    style = MaterialTheme.typography.headlineSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun CostChartCard(costPerDay: List<DailyCost>, modifier: Modifier = Modifier) {
    AppCard(modifier = modifier.fillMaxWidth()) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.stats_page_cost_30d),
                    style = MaterialTheme.typography.titleMedium,
                )
                val total = costPerDay.sumOf { it.usd }
                val anyEstimated = costPerDay.any { it.estimated }
                Text(
                    text = formatUsdLabel(total, anyEstimated),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AppBarChart(
                values = costPerDay.map { it.usd },
                description = stringResource(R.string.stats_page_cost_30d) + ": " +
                    formatUsdLabel(costPerDay.sumOf { it.usd }, costPerDay.any { it.estimated }),
            )
            Text(
                text = stringResource(R.string.stats_page_cost_footnote),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun TopModelsCard(models: List<ModelSpend>, modifier: Modifier = Modifier) {
    if (models.isEmpty()) return
    AppCard(modifier = modifier.fillMaxWidth()) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.stats_page_top_models),
                style = MaterialTheme.typography.titleMedium,
            )
            models.forEach { model ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = model.modelName ?: stringResource(R.string.stats_unknown_model),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(R.string.stats_page_tokens_format, formatTokens(model.totalTokens)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = formatUsdLabel(model.usd, model.estimated),
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
            }
        }
    }
}

/** Calls made outside a chat turn (titles, research, the journal...), per kind. */
@Composable
private fun BackgroundSpendCard(spend: List<BackgroundSpend>, modifier: Modifier = Modifier) {
    if (spend.isEmpty()) return
    AppCard(modifier = modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = stringResource(R.string.stats_page_background),
                style = MaterialTheme.typography.titleMedium,
            )
            spend.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = backgroundSourceLabel(row.source),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(R.string.stats_page_background_calls, row.calls, formatTokens(row.totalTokens)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(text = formatUsdLabel(row.usd, row.estimated), style = MaterialTheme.typography.titleSmall)
                }
            }
        }
    }
}

@Composable
private fun backgroundSourceLabel(source: String): String = when (source) {
    "title" -> stringResource(R.string.stats_bg_title)
    "research" -> stringResource(R.string.stats_bg_research)
    "judge" -> stringResource(R.string.stats_bg_judge)
    "memory_extraction", "memory_distillation", "profile" -> stringResource(R.string.stats_bg_memory)
    "commitments" -> stringResource(R.string.stats_bg_commitments)
    "compaction" -> stringResource(R.string.stats_bg_compaction)
    "planning" -> stringResource(R.string.stats_bg_planning)
    "translation" -> stringResource(R.string.stats_bg_translation)
    "ocr" -> stringResource(R.string.stats_bg_ocr)
    "panel" -> stringResource(R.string.stats_bg_panel)
    else -> source.replace('_', ' ')
}

@Composable
private fun TopConversationsCard(
    conversations: List<ConversationSpend>,
    modifier: Modifier = Modifier,
) {
    if (conversations.isEmpty()) return
    val navController = LocalNavController.current
    AppCard(modifier = modifier.fillMaxWidth()) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.stats_page_top_conversations),
                style = MaterialTheme.typography.titleMedium,
            )
            conversations.forEach { spend ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            navController.navigate(Screen.Chat(id = spend.conversationId))
                        },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = spend.title?.takeIf { it.isNotBlank() }
                                ?: stringResource(R.string.stats_page_untitled),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = stringResource(R.string.stats_page_tokens_format, formatTokens(spend.totalTokens)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = formatUsdLabel(spend.usd, spend.estimated),
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun formatUsdLabel(usd: Double?, estimated: Boolean): String =
    if (usd == null) "-" else CostEngine.formatUsd(usd) + if (estimated) " *" else ""

/** SOTA round - provider health: TTFT percentiles + success rate per provider·model (7d). */
@Composable
private fun ProviderHealthCard(
    rows: List<me.rerere.rikkahub.data.ai.telemetry.ProviderHealthRow>,
    modifier: Modifier = Modifier,
) {
    AppCard(modifier = modifier.fillMaxWidth()) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.stats_provider_health),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.stats_provider_health_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            rows.take(8).forEach { row ->
                Column {
                    Text(
                        text = "${row.provider} \u00b7 ${row.model}",
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(
                            R.string.stats_provider_health_row,
                            row.samples,
                            (row.successRate * 100).toInt(),
                            row.p50TtftMs?.toString() ?: "\u2013",
                            row.p95TtftMs?.toString() ?: "\u2013",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
