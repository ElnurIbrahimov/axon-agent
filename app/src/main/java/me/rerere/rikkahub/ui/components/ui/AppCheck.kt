package me.rerere.rikkahub.ui.components.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.hooks.rememberReducedMotion

/**
 * The app's round check for "done": an outlined ring that fills terracotta from the middle,
 * then draws its tick. Checking buzzes once (confirm); unchecking ticks off. [onCheckedChange]
 * null shows the state only (no touch target). Honours reduced motion: the state snaps.
 */
@Composable
fun AppCheck(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val reduced = rememberReducedMotion()
    val haptics = rememberAppHaptics()
    val fill by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = if (reduced) snap() else tween(durationMillis = 200, easing = FastOutSlowInEasing),
        label = "appCheckFill",
    )
    val tick by animateFloatAsState(
        targetValue = if (checked) 1f else 0f,
        animationSpec = when {
            reduced -> snap()
            checked -> tween(durationMillis = 220, delayMillis = 120, easing = FastOutSlowInEasing)
            else -> tween(durationMillis = 100)
        },
        label = "appCheckTick",
    )
    val accent = MaterialTheme.colorScheme.primary
    val onAccent = MaterialTheme.colorScheme.onPrimary
    val ring = MaterialTheme.colorScheme.onSurfaceVariant
    val touch = if (onCheckedChange != null) {
        Modifier
            .minimumInteractiveComponentSize()
            .clip(CircleShape)
            .toggleable(
                value = checked,
                role = Role.Checkbox,
                onValueChange = { next ->
                    if (next) haptics.confirm() else haptics.toggle(false)
                    onCheckedChange(next)
                },
            )
    } else {
        Modifier.semantics { toggleableState = ToggleableState(checked) }
    }
    Box(modifier = modifier.then(touch), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.size(22.dp)) {
            val stroke = 1.6.dp.toPx()
            val radius = size.minDimension / 2f
            drawCircle(
                color = lerp(ring, accent, fill),
                radius = radius - stroke / 2f,
                style = Stroke(width = stroke),
            )
            if (fill > 0f) drawCircle(color = accent, radius = radius * fill)
            if (tick > 0f) {
                val path = Path().apply {
                    moveTo(size.width * 0.28f, size.height * 0.52f)
                    lineTo(size.width * 0.44f, size.height * 0.67f)
                    lineTo(size.width * 0.73f, size.height * 0.36f)
                }
                val measure = PathMeasure()
                measure.setPath(path, false)
                val drawn = Path()
                measure.getSegment(0f, measure.length * tick, drawn, true)
                drawPath(
                    path = drawn,
                    color = onAccent,
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                )
            }
        }
    }
}

/**
 * Text that a line strikes through when [struck], drawn left to right across each line in turn,
 * as a pen would. The text fades to the muted colour with it. Reduced motion: no drawing, it is
 * simply struck.
 */
@Composable
fun AppStrikeText(
    text: String,
    struck: Boolean,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    val reduced = rememberReducedMotion()
    val progress by animateFloatAsState(
        targetValue = if (struck) 1f else 0f,
        animationSpec = if (reduced) snap() else tween(durationMillis = 320, easing = FastOutSlowInEasing),
        label = "appStrike",
    )
    val ink = color.takeOrElse { style.color.takeOrElse { LocalContentColor.current } }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val textColor by animateColorAsState(
        targetValue = if (struck) muted else ink,
        animationSpec = if (reduced) snap() else tween(durationMillis = 320),
        label = "appStrikeColor",
    )
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    Text(
        text = text,
        style = style,
        color = textColor,
        maxLines = maxLines,
        overflow = overflow,
        onTextLayout = { layout = it },
        modifier = modifier.drawWithContent {
            drawContent()
            val result = layout ?: return@drawWithContent
            if (progress <= 0f) return@drawWithContent
            val widths = (0 until result.lineCount).map { result.getLineRight(it) - result.getLineLeft(it) }
            strikeSegments(widths, progress).forEachIndexed { line, length ->
                if (length <= 0f) return@forEachIndexed
                val y = (result.getLineTop(line) + result.getLineBottom(line)) / 2f
                val x = result.getLineLeft(line)
                drawLine(
                    color = muted,
                    start = Offset(x, y),
                    end = Offset(x + length, y),
                    strokeWidth = 1.5.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        },
    )
}

/**
 * How much of each line the strike covers at [progress] (0-1) of the whole text: the lines fill
 * in reading order, one after another.
 */
internal fun strikeSegments(lineWidths: List<Float>, progress: Float): List<Float> {
    var left = lineWidths.sum() * progress.coerceIn(0f, 1f)
    return lineWidths.map { width ->
        val drawn = left.coerceIn(0f, width.coerceAtLeast(0f))
        left -= drawn
        drawn
    }
}
