package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.highlight.CodeHighlightText
import me.rerere.rikkahub.ui.theme.CodeBlockColors
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import kotlin.math.ceil

/** Rows a code block being written grows to; past that it glides through its newest lines. */
internal const val LIVE_CODE_ROWS = 10

/** Lines drawn above a full live window, so a glide always has written lines to slide through. */
internal const val LIVE_CODE_SLACK = 4

/**
 * Which lines a code block draws and how many rows it shows.
 *
 * @property first the first line drawn (0-based).
 * @property drawn how many lines are drawn, from [first].
 * @property visible how many rows the block shows.
 * @property atEnd the block shows its newest lines (its reply is still being written).
 */
internal data class CodeRows(val first: Int, val drawn: Int, val visible: Int, val atEnd: Boolean)

/**
 * How a code block of [lineCount] lines is drawn.
 *
 * While its reply is [streaming] a block has ONE presentation, whether or not its fence has closed:
 * a window on its newest lines that grows a row at a time to [LIVE_CODE_ROWS] and then glides. So
 * the rows it shows never shrink and it never jumps back to its first lines mid-reply. Once the reply
 * ends it shows its first [foldLimit] lines (all of them when [expanded]).
 */
internal fun liveCodeRows(lineCount: Int, streaming: Boolean, foldLimit: Int, expanded: Boolean = false): CodeRows {
    val lines = lineCount.coerceAtLeast(1)
    if (streaming) {
        val visible = minOf(lines, LIVE_CODE_ROWS)
        val drawn = minOf(lines, visible + LIVE_CODE_SLACK)
        return CodeRows(first = lines - drawn, drawn = drawn, visible = visible, atEnd = true)
    }
    val visible = if (expanded) lines else minOf(lines, foldLimit.coerceAtLeast(1))
    return CodeRows(first = 0, drawn = visible, visible = visible, atEnd = false)
}

/** The lines of a block being written; a trailing empty line (the next line, not begun) is not one. */
internal fun liveCodeLines(code: String): List<String> {
    val lines = code.lines()
    return if (lines.size > 1 && lines.last().isEmpty()) lines.dropLast(1) else lines
}

/**
 * A code block still being written: its newest lines in a window that grows to [LIVE_CODE_ROWS] rows
 * and then glides (older lines slide up under a fade, the newest slides in at the bottom). Lines do
 * not wrap here (each line is one row, so the glide is exact); the finished block wraps as set.
 */
@Composable
internal fun LiveCodeView(
    lines: List<String>,
    rows: CodeRows,
    language: String,
    textStyle: TextStyle,
    colors: CodeBlockColors,
    showLineNumbers: Boolean,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val lineHeight: TextUnit = if (textStyle.lineHeight.isSp) textStyle.lineHeight else 20.sp
    val fontSize: TextUnit = if (textStyle.fontSize.isSp) textStyle.fontSize else 13.sp
    // A multi-line Text advances each line by the line height rounded up to a whole pixel.
    val linePx = with(density) { ceil(lineHeight.toPx()) }
    val maxHeight = with(density) { lineHeight.toDp() } * LIVE_CODE_ROWS
    GlideViewport(
        maxHeight = maxHeight,
        modifier = modifier.fillMaxWidth(),
        anchorEnd = true,
        hiddenAbovePx = rows.first * linePx,
        topFade = 24.dp,
        fadeColor = colors.background,
    ) {
        val window = remember(lines, rows.first, rows.drawn) {
            lines.subList(rows.first, (rows.first + rows.drawn).coerceAtMost(lines.size)).joinToString("\n")
        }
        Row(modifier = Modifier.fillMaxWidth()) {
            if (showLineNumbers) {
                val last = rows.first + rows.drawn
                val numbers = remember(rows.first, last) {
                    val width = maxOf(2, last.toString().length)
                    (rows.first + 1..last).joinToString("\n") { it.toString().padStart(width, ' ') }
                }
                Text(
                    text = numbers,
                    fontSize = fontSize,
                    lineHeight = lineHeight,
                    fontFamily = JetbrainsMono,
                    color = colors.lineNumber,
                    softWrap = false,
                    modifier = Modifier.padding(end = 8.dp),
                )
            }
            CodeHighlightText(
                code = window,
                language = language,
                fontSize = fontSize,
                lineHeight = lineHeight,
                colors = colors.palette,
                overflow = TextOverflow.Clip,
                softWrap = false,
                fontFamily = JetbrainsMono,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
