package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.modifier.pressScale
import me.rerere.hugeicons.stroke.Analytics01
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.datetime.toJavaLocalDateTime
import me.rerere.ai.ui.UIMessage
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown02
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.CoinsDollar
import me.rerere.hugeicons.stroke.Database01
import me.rerere.hugeicons.stroke.Flash
import me.rerere.hugeicons.stroke.InformationCircle
import me.rerere.hugeicons.stroke.Timer02
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.formatNumber
import me.rerere.rikkahub.utils.toFixed
import java.text.NumberFormat
import java.time.Duration
import kotlin.math.roundToInt

/** One figure of the stats row: its icon, the short value on the row, and the labelled full value. */
private class NerdStat(val icon: ImageVector, val short: String, val label: String, val full: String)

/**
 * The reply's stats as one icon in its button row, beside Copy, Regenerate and Read aloud.
 * A tap opens every labelled value (input, output, cache, cost, speed, time) and the trace.
 */
@Composable
fun ChatMessageNerdLine(
    message: UIMessage,
    modifier: Modifier = Modifier,
    onTraceClick: (() -> Unit)? = null,
    /** The reply's model: its prices give an estimated cost when the provider reports none. */
    model: me.rerere.ai.provider.Model? = null,
) {
    val settings = LocalSettings.current.displaySetting
    val usage = message.usage
    // The clickable hot zone must exist only when the line actually
    // shows something; an empty strip was an invisible tap trap near the bubble.
    if (!settings.showTokenUsage || usage == null) return

    val inputLabel = stringResource(R.string.accessibility_input_tokens)
    val outputLabel = stringResource(R.string.accessibility_output_tokens)
    val cachedLabel = stringResource(R.string.nerd_stats_cached)
    val costLabel = stringResource(R.string.accessibility_cost)
    val speedLabel = stringResource(R.string.accessibility_speed)
    val durationLabel = stringResource(R.string.accessibility_duration)
    val timeLabel = stringResource(R.string.chat_trace_duration)
    val integers = remember { NumberFormat.getIntegerInstance() }

    val stats = mutableListOf<NerdStat>()
    // The row is spoken in words for accessibility.
    val spoken = mutableListOf<String>()
    stats += NerdStat(HugeIcons.ArrowUp02, usage.promptTokens.formatNumber(), inputLabel, integers.format(usage.promptTokens))
    spoken += "$inputLabel ${usage.promptTokens.formatNumber()}"
    stats += NerdStat(HugeIcons.ArrowDown02, usage.completionTokens.formatNumber(), outputLabel, integers.format(usage.completionTokens))
    spoken += "$outputLabel ${usage.completionTokens.formatNumber()}"
    // Cache rate: promptTokens counts hits and misses together on every
    // provider that reports a cached figure (issue #23).
    if (usage.cachedTokens > 0 && usage.promptTokens > 0) {
        val hit = usage.cachedTokens.coerceAtMost(usage.promptTokens)
        val percent = "${hit * 100 / usage.promptTokens}%"
        stats += NerdStat(HugeIcons.Database01, percent, cachedLabel, percent)
    }
    // The provider's own figure, or an estimate from the model's prices marked with "≈".
    val trace = MessageTrace.build(message, model, providerLabel = null, contextWindow = null)
    val cost = trace.costUsd
    if (cost != null && cost > 0.0) {
        val shown = (if (trace.costIsEstimate) "≈" else "") + formatCost(cost)
        stats += NerdStat(HugeIcons.CoinsDollar, shown, costLabel, shown)
        spoken += "$costLabel $shown"
    }
    val finishedAt = message.finishedAt
    if (finishedAt != null) {
        val duration = Duration.between(message.createdAt.toJavaLocalDateTime(), finishedAt.toJavaLocalDateTime())
        // A same-millisecond finish made the divisor 0 ("Infinity tok/s").
        val durationMs = duration.toMillis().coerceAtLeast(1L)
        val tps = usage.completionTokens.toFloat() / durationMs * 1000
        val seconds = (durationMs / 1000f).toFixed(1)
        stats += NerdStat(
            HugeIcons.Flash,
            "${tps.roundToInt()} t/s",
            speedLabel,
            stringResource(R.string.nerd_stats_speed_value, tps.toFixed(1)),
        )
        spoken += "$speedLabel ${tps.toFixed(1)}"
        stats += NerdStat(HugeIcons.Timer02, "${seconds}s", timeLabel, stringResource(R.string.nerd_stats_time_value, seconds))
        spoken += "$durationLabel ${seconds}s"
    }

    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    var showDetails by rememberSaveable { mutableStateOf(false) }
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Box(modifier = modifier) {
        // The same 48dp round button as its neighbours in the row; it is read out in full.
        Box(
            modifier = Modifier
                .pressScale(interaction)
                .clip(CircleShape)
                .clickable(
                    interactionSource = interaction,
                    indication = androidx.compose.foundation.LocalIndication.current,
                    role = Role.Button,
                ) { showDetails = true }
                .size(48.dp)
                .semantics { contentDescription = spoken.joinToString(", ") },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = HugeIcons.Analytics01,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = tint.copy(alpha = MessageActionIconAlpha),
            )
        }
        AppDropdownMenu(expanded = showDetails, onDismissRequest = { showDetails = false }) {
            stats.forEach { stat -> NerdStatRow(stat, tint) }
            if (onTraceClick != null) {
                HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.appSurfaces.cardBorder)
                AppMenuItem(
                    text = { Text(stringResource(R.string.chat_trace_title)) },
                    leadingIcon = { Icon(HugeIcons.InformationCircle, contentDescription = null) },
                    onClick = {
                        showDetails = false
                        onTraceClick()
                    },
                )
            }
        }
    }
}

/** A popup line: icon, label, and the full value in tabular figures. */
@Composable
private fun NerdStatRow(stat: NerdStat, tint: Color) {
    val text = MaterialTheme.typography.bodySmall
    Row(
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        Icon(stat.icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        Text(stat.label, style = text, color = tint, modifier = Modifier.weight(1f))
        Text(stat.full, style = text.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.onSurface)
    }
}

// Generation cost is often a tiny fraction of a cent, so a fixed decimal count would show
// "$0.0000". Render up to 6 decimals and trim trailing zeros (e.g. "$0.0123", "$0.000045").
// A positive cost smaller than 1e-6 would round to zero at 6dp and read as "$0" (free), which
// is misleading; clamp those to a "<$0.000001" form so a real charge never displays as free.
// Shared by the nerd line and the room strip: a real price, so it is production code and
// deliberately not tests-only.
internal fun formatCost(cost: Double): String {
    val rounded = java.math.BigDecimal(cost)
        .setScale(6, java.math.RoundingMode.HALF_UP)
    if (cost > 0.0 && rounded.signum() == 0) {
        return "<$0.000001"
    }
    val s = rounded.stripTrailingZeros().toPlainString()
    return "$" + s
}

