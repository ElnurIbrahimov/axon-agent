package me.rerere.rikkahub.ui.components.message

import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.ChartParse
import me.rerere.rikkahub.data.ai.tools.local.ChartSpec
import me.rerere.rikkahub.data.ai.tools.local.RENDER_CHART_TOOL
import me.rerere.rikkahub.data.ai.tools.local.chartSummary
import me.rerere.rikkahub.data.ai.tools.local.parseChart
import me.rerere.rikkahub.data.ai.tools.local.pointLabel
import me.rerere.rikkahub.ui.components.ui.BitmapComposer
import me.rerere.rikkahub.ui.theme.AxonTheme
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.exportImage
import me.rerere.rikkahub.utils.getActivity
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** A chart the model drew: shown in the message like an image, not folded into the steps. */
internal fun UIMessagePart.isChartCard(): Boolean =
    this is UIMessagePart.Tool && toolName == RENDER_CHART_TOOL && isExecuted && parseChart(input) is ChartParse.Ok

/** The chart card in a reply: title, chart, legend; tap opens it full screen with Save. */
@Composable
internal fun ChatChartCard(tool: UIMessagePart.Tool, modifier: Modifier = Modifier) {
    val spec = remember(tool.input) { (parseChart(tool.input) as? ChartParse.Ok)?.spec } ?: return
    var fullScreen by remember { mutableStateOf(false) }
    val openLabel = stringResource(R.string.chat_chart_open)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .clickable(onClickLabel = openLabel) { fullScreen = true },
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.appSurfaces.card,
    ) {
        ChartBody(spec = spec, chartHeight = 220, modifier = Modifier.padding(14.dp))
    }
    if (fullScreen) {
        ChartFullScreen(spec = spec, onDismiss = { fullScreen = false })
    }
}

@Composable
private fun ChartFullScreen(spec: ChartSpec, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val savedText = stringResource(R.string.chat_chart_saved)
    val failedText = stringResource(R.string.export_image_failed)
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = {
                        val activity = context.getActivity() ?: return@IconButton
                        scope.launch {
                            val ok = runCatching {
                                val bitmap = BitmapComposer(scope).composableToBitmap(
                                    activity = activity,
                                    width = 540.dp,
                                    screenDensity = density,
                                ) {
                                    AxonTheme {
                                        Surface(color = MaterialTheme.colorScheme.surface) {
                                            ChartBody(spec = spec, chartHeight = 300, modifier = Modifier.padding(16.dp))
                                        }
                                    }
                                }
                                withContext(Dispatchers.IO) {
                                    context.exportImage(activity, bitmap, "chart-${System.currentTimeMillis()}.png")
                                }
                                bitmap.recycle()
                            }.isSuccess
                            Toast.makeText(context, if (ok) savedText else failedText, Toast.LENGTH_SHORT).show()
                        }
                    }) {
                        Icon(HugeIcons.Download01, stringResource(R.string.chat_chart_save))
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(HugeIcons.Cancel01, stringResource(R.string.image_preview_close))
                    }
                }
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    ChartBody(spec = spec, chartHeight = 360)
                }
            }
        }
    }
}

/** Clay colours for up to six series. */
@Composable
private fun chartPalette(): List<Color> {
    val s = MaterialTheme.colorScheme
    return listOf(s.primary, s.tertiary, s.secondary, s.error, s.onSurfaceVariant, s.primary.copy(alpha = 0.5f))
}

@Composable
private fun ChartBody(spec: ChartSpec, chartHeight: Int, modifier: Modifier = Modifier) {
    val palette = chartPalette()
    val summary = remember(spec) { chartSummary(spec) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (spec.title.isNotBlank()) {
            Text(spec.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (spec.yLabel.isNotBlank()) {
            Text(spec.yLabel, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        ChartCanvas(
            spec = spec,
            palette = palette,
            modifier = Modifier
                .fillMaxWidth()
                .height(chartHeight.dp)
                .semantics { contentDescription = summary },
        )
        if (spec.xLabel.isNotBlank()) {
            Text(
                spec.xLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
        }
        // A pie's legend names its slices; the other charts name their series.
        val legend = if (spec.type == "pie") spec.categories else spec.series.mapIndexed { i, s -> s.name.ifBlank { "${i + 1}" } }
        if (spec.type == "pie" || spec.series.size > 1 || spec.series.first().name.isNotBlank()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                legend.forEachIndexed { i, name ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(palette[i % palette.size]),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(name, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

/** Round axis steps (1, 2, 5 x 10^n) from [min] to [max]. */
internal fun niceTicks(min: Double, max: Double, count: Int = 4): List<Double> {
    if (min == max) return listOf(min)
    val raw = (max - min) / count
    val magnitude = 10.0.pow(floor(log10(raw)))
    val step = listOf(1.0, 2.0, 5.0, 10.0).map { it * magnitude }.first { it >= raw }
    val start = floor(min / step) * step
    val end = ceil(max / step) * step
    return generateSequence(start) { it + step }.takeWhile { it <= end + step / 2 }.toList()
}

private fun Double.tickLabel(): String = when {
    abs(this) >= 1_000_000 -> "%.1fM".format(this / 1_000_000)
    abs(this) >= 10_000 -> "%.0fk".format(this / 1_000)
    this == floor(this) -> toLong().toString()
    else -> "%.2f".format(this).trimEnd('0').trimEnd('.')
}

/** The pie: one slice per value, clockwise from the top, a gap of the card colour between slices. */
@Composable
private fun PieCanvas(spec: ChartSpec, palette: List<Color>, modifier: Modifier = Modifier) {
    val gap = MaterialTheme.colorScheme.surface
    val values = spec.series.first().values
    val total = values.sum()
    Canvas(modifier = modifier) {
        val diameter = minOf(size.width, size.height) * 0.92f
        val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
        var start = -90f
        values.forEachIndexed { i, v ->
            val sweep = (v / total * 360.0).toFloat()
            drawArc(palette[i % palette.size], start, sweep, useCenter = true, topLeft = topLeft, size = Size(diameter, diameter))
            drawArc(gap, start, sweep, useCenter = true, topLeft = topLeft, size = Size(diameter, diameter), style = Stroke(width = 2.dp.toPx()))
            start += sweep
        }
    }
}

@Composable
private fun ChartCanvas(spec: ChartSpec, palette: List<Color>, modifier: Modifier = Modifier) {
    if (spec.type == "pie") {
        PieCanvas(spec, palette, modifier)
        return
    }
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val stacked = spec.type == "stacked_bar"
    val barLike = spec.type == "bar" || stacked
    // A stacked bar reaches the sum of its positive (or negative) parts.
    val values = if (stacked) {
        spec.categories.indices.flatMap { p ->
            val parts = spec.series.mapNotNull { it.values.getOrNull(p) }
            listOf(parts.filter { it > 0 }.sum(), parts.filter { it < 0 }.sum())
        }
    } else {
        spec.series.flatMap { it.values }
    }
    val yMin = if (barLike) minOf(0.0, values.min()) else values.min()
    val yMax = if (barLike) maxOf(0.0, values.max()) else values.max()
    val yTicks = remember(yMin, yMax) { niceTicks(yMin, yMax) }
    val xs = spec.series.flatMap { it.x.orEmpty() }
    val numericX = spec.type == "scatter" || (spec.categories.isEmpty() && xs.isNotEmpty())
    val xTicks = remember(xs) { if (numericX && xs.isNotEmpty()) niceTicks(xs.min(), xs.max()) else emptyList() }
    val points = spec.series.maxOf { it.values.size }

    Canvas(modifier = modifier) {
        val left = 40.dp.toPx()
        val bottom = 20.dp.toPx()
        val plot = Size(size.width - left - 4.dp.toPx(), size.height - bottom - 6.dp.toPx())
        val top = 6.dp.toPx()
        val lo = yTicks.first()
        val hi = yTicks.last().takeIf { it > lo } ?: (lo + 1)
        fun y(v: Double) = top + plot.height * (1 - ((v - lo) / (hi - lo))).toFloat()

        yTicks.forEach { t ->
            val py = y(t)
            drawLine(gridColor, Offset(left, py), Offset(left + plot.width, py), strokeWidth = 1f)
            drawLabel(measurer, t.tickLabel(), labelStyle, Offset(0f, py), alignRight = left - 6.dp.toPx())
        }

        if (numericX) {
            val xlo = xTicks.firstOrNull() ?: 0.0
            val xhi = xTicks.lastOrNull()?.takeIf { it > xlo } ?: (xlo + 1)
            fun x(v: Double) = left + plot.width * ((v - xlo) / (xhi - xlo)).toFloat()
            xTicks.forEach { t -> drawLabel(measurer, t.tickLabel(), labelStyle, Offset(x(t), top + plot.height + 4.dp.toPx()), center = true) }
            spec.series.forEachIndexed { i, s ->
                val color = palette[i % palette.size]
                val pts = s.values.indices.map { p -> Offset(x(s.x!![p]), y(s.values[p])) }
                if (spec.type == "line") drawSeriesLine(pts, color)
                if (spec.type == "scatter" || pts.size <= 40) pts.forEach { drawCircle(color, 3.dp.toPx(), it) }
            }
        } else {
            val slot = plot.width / points
            val labelEvery = ((points + 5) / 6).coerceAtLeast(1)
            for (p in 0 until points step labelEvery) {
                val label = spec.pointLabel(spec.series.first(), p)
                drawLabel(measurer, label, labelStyle, Offset(left + slot * (p + 0.5f), top + plot.height + 4.dp.toPx()), center = true, maxWidth = slot * labelEvery)
            }
            if (stacked) {
                val barWidth = slot * 0.6f
                for (p in 0 until points) {
                    var up = 0.0
                    var down = 0.0
                    spec.series.forEachIndexed { i, s ->
                        val v = s.values.getOrNull(p) ?: return@forEachIndexed
                        val from = if (v >= 0) up else down
                        val to = from + v
                        if (v >= 0) up = to else down = to
                        val x0 = left + slot * p + (slot - barWidth) / 2
                        val y0 = y(from)
                        val y1 = y(to)
                        drawRect(palette[i % palette.size], Offset(x0, minOf(y0, y1)), Size(barWidth, abs(y1 - y0)))
                    }
                }
            } else if (spec.type == "bar") {
                val group = slot * 0.75f
                val barWidth = group / spec.series.size
                val zero = y(0.0.coerceIn(lo, hi))
                spec.series.forEachIndexed { i, s ->
                    val color = palette[i % palette.size]
                    s.values.forEachIndexed { p, v ->
                        val x0 = left + slot * p + (slot - group) / 2 + barWidth * i
                        val yv = y(v)
                        drawRect(color, Offset(x0, minOf(yv, zero)), Size(barWidth * 0.9f, abs(zero - yv)))
                    }
                }
            } else {
                spec.series.forEachIndexed { i, s ->
                    val color = palette[i % palette.size]
                    val pts = s.values.mapIndexed { p, v -> Offset(left + slot * (p + 0.5f), y(v)) }
                    drawSeriesLine(pts, color)
                    if (pts.size <= 40) pts.forEach { drawCircle(color, 3.dp.toPx(), it) }
                }
            }
        }
    }
}

private fun DrawScope.drawSeriesLine(points: List<Offset>, color: Color) {
    if (points.size < 2) return
    val path = Path().apply {
        moveTo(points.first().x, points.first().y)
        points.drop(1).forEach { lineTo(it.x, it.y) }
    }
    drawPath(path, color, style = Stroke(width = 2.dp.toPx()))
}

private fun DrawScope.drawLabel(
    measurer: androidx.compose.ui.text.TextMeasurer,
    text: String,
    style: TextStyle,
    anchor: Offset,
    alignRight: Float? = null,
    center: Boolean = false,
    maxWidth: Float? = null,
) {
    val constraints = if (maxWidth != null && maxWidth > 0f) {
        androidx.compose.ui.unit.Constraints(maxWidth = maxWidth.toInt().coerceAtLeast(1))
    } else {
        androidx.compose.ui.unit.Constraints()
    }
    val layout = measurer.measure(text, style, maxLines = 1, overflow = TextOverflow.Ellipsis, constraints = constraints)
    val x = when {
        alignRight != null -> alignRight - layout.size.width
        center -> anchor.x - layout.size.width / 2f
        else -> anchor.x
    }
    val y = if (center) anchor.y else anchor.y - layout.size.height / 2f
    drawText(layout, topLeft = Offset(x.coerceAtLeast(0f), y.coerceAtLeast(0f)))
}
