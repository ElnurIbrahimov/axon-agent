package me.rerere.rikkahub.ui.components.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import kotlin.math.max
import kotlin.math.sqrt
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion
import me.rerere.rikkahub.ui.theme.appSurfaces

/*
 * The kit's charts: a score ring, a labelled bar, a calibration plot, a day heatmap and a small
 * bar chart. Numbers that are pictures are drawn here once, in the theme's colours, so Stats, How
 * well Axon knows you and the Journal share one look. Each grows in once unless motion is reduced.
 */

/** Grows from 0 to 1 once when first shown; 1 at once under reduced motion. */
@Composable
private fun rememberGrowIn(): Animatable<Float, *> {
    val reduced = rememberReducedMotion()
    val grow = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!reduced) grow.animateTo(1f, tween(durationMillis = 700, easing = FastOutSlowInEasing))
    }
    return grow
}

/**
 * A ring gauge: [fraction] (0-1) of a full turn in [color] over a track, starting at twelve
 * o'clock; null draws the track only. [content] sits in the middle (the number).
 */
@Composable
fun AppRing(
    fraction: Float?,
    modifier: Modifier = Modifier,
    size: Dp = 104.dp,
    stroke: Dp = 10.dp,
    color: Color = MaterialTheme.colorScheme.primary,
    trackColor: Color = MaterialTheme.appSurfaces.raised,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val grow = rememberGrowIn()
    Box(modifier = modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.size(size)) {
            val width = stroke.toPx()
            val inset = width / 2f
            val arcSize = Size(this.size.width - width, this.size.height - width)
            drawArc(
                color = trackColor,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = width),
            )
            val sweep = ringSweep(fraction) * grow.value
            if (sweep > 0f) {
                drawArc(
                    color = color,
                    startAngle = -90f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = width, cap = StrokeCap.Round),
                )
            }
        }
        content()
    }
}

/** The ring's sweep in degrees for [fraction]; a tiny non-zero score still shows a dot. */
internal fun ringSweep(fraction: Float?): Float = when {
    fraction == null || fraction <= 0f -> 0f
    else -> (fraction.coerceAtMost(1f) * 360f).coerceAtLeast(4f)
}

/**
 * One labelled bar: [label] and [value] on a line, a rounded bar filled to [fraction] (0-1) under
 * them, and an optional grey [caption]. A null fraction leaves the track empty.
 */
@Composable
fun AppBarRow(
    label: String,
    fraction: Float?,
    value: String,
    modifier: Modifier = Modifier,
    caption: String? = null,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    val grow = rememberGrowIn()
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(text = value, style = MaterialTheme.typography.titleMedium)
        }
        val track = MaterialTheme.appSurfaces.raised
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(CircleShape),
        ) {
            val radius = CornerRadius(size.height / 2f)
            drawRoundRect(color = track, cornerRadius = radius)
            val filled = barFill(fraction) * grow.value
            if (filled > 0f) {
                drawRoundRect(color = color, size = Size(size.width * filled, size.height), cornerRadius = radius)
            }
        }
        if (caption != null) {
            Text(
                text = caption,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** A bar's filled share: null or none is empty; a small non-zero share still shows a sliver. */
internal fun barFill(fraction: Float?): Float = when {
    fraction == null || fraction <= 0f -> 0f
    else -> fraction.coerceIn(0.03f, 1f)
}

/** One calibration point: how sure (0-1) against how often right (0-1), from [n] guesses. */
@Immutable
data class CalibrationPoint(val sure: Float, val right: Float, val n: Int)

/**
 * "How sure" against "how right": the diagonal is perfect honesty (as sure as it was right), dots
 * above it were too modest, below it too sure. A dot's size follows its number of guesses.
 * [description] is read aloud in place of the picture.
 */
@Composable
fun AppCalibrationPlot(
    points: List<CalibrationPoint>,
    sureLabel: String,
    rightLabel: String,
    description: String,
    modifier: Modifier = Modifier,
) {
    val grow = rememberGrowIn()
    val measurer = rememberTextMeasurer()
    val axis = MaterialTheme.colorScheme.outlineVariant
    val diagonal = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    val dot = MaterialTheme.colorScheme.primary
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    val maxN = points.maxOfOrNull { it.n } ?: 1
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(1.4f)
            .semantics { contentDescription = description },
    ) {
        val left = 30.dp.toPx()
        val bottom = 22.dp.toPx()
        val top = 10.dp.toPx()
        val right = 12.dp.toPx()
        val plot = Size(size.width - left - right, size.height - top - bottom)
        fun at(sure: Float, rightShare: Float) = Offset(
            x = left + plot.width * sure.coerceIn(0f, 1f),
            y = top + plot.height * (1f - rightShare.coerceIn(0f, 1f)),
        )
        // Axes and the 50% guides.
        drawLine(axis, Offset(left, top), Offset(left, top + plot.height), strokeWidth = 1.dp.toPx())
        drawLine(axis, Offset(left, top + plot.height), Offset(left + plot.width, top + plot.height), strokeWidth = 1.dp.toPx())
        drawLine(
            color = axis.copy(alpha = 0.5f),
            start = at(0f, 0.5f),
            end = at(1f, 0.5f),
            strokeWidth = 1.dp.toPx(),
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())),
        )
        // Perfect honesty.
        drawLine(
            color = diagonal,
            start = at(0f, 0f),
            end = at(grow.value, grow.value),
            strokeWidth = 1.5.dp.toPx(),
            cap = StrokeCap.Round,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())),
        )
        // Axis numbers: 0, 50 and 100 on each side, and the two axis names.
        listOf(0f, 0.5f, 1f).forEach { mark ->
            val text = "${(mark * 100).toInt()}"
            val yLayout = measurer.measure(text, labelStyle)
            drawText(yLayout, topLeft = Offset(left - yLayout.size.width - 6.dp.toPx(), at(0f, mark).y - yLayout.size.height / 2f))
        }
        val sure = measurer.measure(sureLabel, labelStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        drawText(sure, topLeft = Offset(left + plot.width - sure.size.width, top + plot.height + 4.dp.toPx()))
        val rightText = measurer.measure(rightLabel, labelStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        drawText(rightText, topLeft = Offset(left + 6.dp.toPx(), top))
        // The points, biggest first so small ones stay visible on top.
        points.sortedByDescending { it.n }.forEach { point ->
            val radius = calibrationDotRadius(point.n, maxN) * 12.dp.toPx() * grow.value
            val center = at(point.sure, point.right)
            drawCircle(color = dot.copy(alpha = 0.22f), radius = radius, center = center)
            drawCircle(color = dot, radius = max(radius * 0.45f, 2.5.dp.toPx() * grow.value), center = center)
        }
    }
}

/** A dot's radius as a share (0.35-1) of the largest, by area: area follows the guess count. */
internal fun calibrationDotRadius(n: Int, maxN: Int): Float {
    if (n <= 0 || maxN <= 0) return 0.35f
    return (sqrt(n.toFloat() / maxN.toFloat())).coerceIn(0.35f, 1f)
}

/**
 * A year of days as a grid of weeks (Sunday on top), only as many whole weeks as fit the width:
 * the newest week is on the right and nothing is cut at the left edge. [dayLabels] are the seven
 * row labels from Sunday (blank for none); [monthLabel] names the month a column starts.
 */
@Composable
fun AppHeatmap(
    countsPerDay: Map<LocalDate, Int>,
    dayLabels: List<String>,
    monthLabel: (LocalDate) -> String,
    modifier: Modifier = Modifier,
    today: LocalDate = LocalDate.now(),
    maxWeeks: Int = 53,
) {
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall.copy(
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = MaterialTheme.typography.labelSmall.fontSize * 0.8f,
    )
    val empty = MaterialTheme.colorScheme.surfaceVariant
    val ink = MaterialTheme.colorScheme.primary
    val levels = remember(countsPerDay) { heatLevels(countsPerDay.values) }
    val density = LocalDensity.current
    val cell = 11.dp
    val gap = 2.dp
    val labelColumn = 16.dp
    val monthRow = 14.dp
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val weeks = with(density) {
            heatmapWeeksThatFit(maxWidth.toPx() - labelColumn.toPx(), cell.toPx(), gap.toPx(), maxWeeks)
        }
        val firstWeek = heatmapFirstWeek(today, weeks)
        val marks = remember(firstWeek, weeks) { heatmapMonthMarks(firstWeek, weeks) }
        val gridHeight = monthRow + cell * 7 + gap * 6 + 2.dp
        Canvas(modifier = Modifier.fillMaxWidth().height(gridHeight)) {
            val cellPx = cell.toPx()
            val gapPx = gap.toPx()
            val gridLeft = labelColumn.toPx()
            val gridTop = monthRow.toPx() + 2.dp.toPx()
            dayLabels.take(7).forEachIndexed { row, label ->
                if (label.isBlank()) return@forEachIndexed
                val layout = measurer.measure(label, labelStyle, maxLines = 1)
                drawText(layout, topLeft = Offset(0f, gridTop + row * (cellPx + gapPx) + (cellPx - layout.size.height) / 2f))
            }
            marks.forEach { (week, date) ->
                val layout = measurer.measure(monthLabel(date), labelStyle, maxLines = 1)
                val x = gridLeft + week * (cellPx + gapPx)
                if (x + layout.size.width <= size.width) drawText(layout, topLeft = Offset(x, 0f))
            }
            val corner = CornerRadius(2.dp.toPx())
            for (week in 0 until weeks) {
                for (dow in 0..6) {
                    val date = firstWeek.plusDays((week * 7 + dow).toLong())
                    val color = if (date.isAfter(today)) {
                        empty.copy(alpha = 0.3f)
                    } else {
                        val level = heatLevel(countsPerDay[date] ?: 0, levels)
                        if (level == 0) empty else ink.copy(alpha = level * 0.25f)
                    }
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(gridLeft + week * (cellPx + gapPx), gridTop + dow * (cellPx + gapPx)),
                        size = Size(cellPx, cellPx),
                        cornerRadius = corner,
                    )
                }
            }
        }
    }
}

/** The heatmap's legend: "Less", five swatches, "More". */
@Composable
fun AppHeatmapLegend(less: String, more: String, modifier: Modifier = Modifier) {
    val empty = MaterialTheme.colorScheme.surfaceVariant
    val ink = MaterialTheme.colorScheme.primary
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(less, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        (0..4).forEach { level ->
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(MaterialTheme.shapes.extraSmall)
                    .background(if (level == 0) empty else ink.copy(alpha = level * 0.25f)),
            )
        }
        Text(more, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Whole weeks of [cell] plus [gap] that fit [widthPx], at least one and at most [maxWeeks]. */
internal fun heatmapWeeksThatFit(widthPx: Float, cellPx: Float, gapPx: Float, maxWeeks: Int): Int {
    if (cellPx <= 0f) return 1
    val fit = ((widthPx + gapPx) / (cellPx + gapPx)).toInt()
    return fit.coerceIn(1, maxWeeks.coerceAtLeast(1))
}

/** The Sunday the first of [weeks] columns starts on, so the last column holds [today]. */
internal fun heatmapFirstWeek(today: LocalDate, weeks: Int): LocalDate =
    today.with(TemporalAdjusters.previousOrSame(DayOfWeek.SUNDAY)).minusWeeks((weeks - 1).toLong())

/**
 * Where month names go: the column whose week holds a month's first day, plus the first column
 * (its own month) when no month starts in the next [minGap] columns. Names closer than [minGap]
 * columns to the previous one are dropped, so none overlap or get cut at the left edge.
 */
internal fun heatmapMonthMarks(firstWeek: LocalDate, weeks: Int, minGap: Int = 3): List<Pair<Int, LocalDate>> {
    val starts = (0 until weeks).mapNotNull { week ->
        val start = firstWeek.plusWeeks(week.toLong())
        (0..6).map { start.plusDays(it.toLong()) }.firstOrNull { it.dayOfMonth == 1 }?.let { week to it }
    }
    val candidates = if (starts.firstOrNull()?.first?.let { it < minGap } == true) {
        starts
    } else {
        listOf(0 to firstWeek) + starts
    }
    val kept = mutableListOf<Pair<Int, LocalDate>>()
    candidates.forEach { mark ->
        if (kept.isEmpty() || mark.first - kept.last().first >= minGap) kept += mark
    }
    return kept
}

/** The three count thresholds (quartiles of the active days) for heat levels 1 to 4. */
internal fun heatLevels(counts: Collection<Int>): Triple<Int, Int, Int> {
    val active = counts.filter { it > 0 }.sorted()
    return Triple(
        active.getOrElse((active.size * 0.25).toInt()) { 1 },
        active.getOrElse((active.size * 0.50).toInt()) { 2 },
        active.getOrElse((active.size * 0.75).toInt()) { 3 },
    )
}

/** A day's heat: 0 for none, then 1-4 by the quartile thresholds. */
internal fun heatLevel(count: Int, levels: Triple<Int, Int, Int>): Int = when {
    count <= 0 -> 0
    count <= levels.first -> 1
    count <= levels.second -> 2
    count <= levels.third -> 3
    else -> 4
}

/**
 * A small bar chart, oldest on the left: each value as a share of the largest. A null value is a
 * day or week with nothing to count, drawn as a faint stub. [description] is read aloud.
 */
@Composable
fun AppBarChart(
    values: List<Double?>,
    description: String,
    modifier: Modifier = Modifier,
    height: Dp = 72.dp,
    color: Color = MaterialTheme.colorScheme.primary,
) {
    val grow = rememberGrowIn()
    val shares = remember(values) { barShares(values) }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .semantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        shares.forEach { share ->
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(((share ?: 0f) * grow.value).coerceAtLeast(MIN_BAR))
                    .clip(MaterialTheme.shapes.extraSmall)
                    .background(color.copy(alpha = if (share != null && share > 0f) 0.85f else 0.15f)),
            )
        }
    }
}

private const val MIN_BAR = 0.03f

/** Each value as a share (0-1) of the largest; null stays null; all zero gives zeros. */
internal fun barShares(values: List<Double?>): List<Float?> {
    val top = values.filterNotNull().maxOrNull()?.takeIf { it > 0.0 } ?: return values.map { v -> v?.let { 0f } }
    return values.map { v -> v?.let { (it / top).toFloat().coerceIn(0f, 1f) } }
}
