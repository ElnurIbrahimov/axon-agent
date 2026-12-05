@file:Suppress("unused")

package me.rerere.rikkahub.ui.components.table

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.context.LocalSettings
import kotlin.math.max

/**
 * DataTable（自定义布局 + 横向滚动 + 行内等高）
 * - 使用 SubcomposeLayout 两阶段测量，避免 Lookahead 下的重复测量异常
 * - 高度自适应内容（不提供纵向滚动）
 * - 宽度可超出视口，外层内置 horizontalScroll
 */
@Composable
fun DataTable(
    headers: List<@Composable () -> Unit>,
    rows: List<List<@Composable () -> Unit>>,
    modifier: Modifier = Modifier,
    cellPadding: Dp = 4.dp,
    cellBorder: BorderStroke? = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
    headerBackground: Color = MaterialTheme.colorScheme.surfaceVariant,
    zebraStriping: Boolean = false,
    columnMinWidths: List<Dp> = emptyList(),
    columnMaxWidths: List<Dp> = emptyList(),
    cellAlignment: Alignment = Alignment.CenterStart,
    outerBorder: BorderStroke? = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    shape: Shape = MaterialTheme.shapes.small,
    stretchToFillWidth: Boolean = true,
    /** Only a rule under each row (no vertical lines), the quieter look used in replies. */
    horizontalRulesOnly: Boolean = false,
    /** Per-column cell alignment (a number column at the end); a column without one takes [cellAlignment]. */
    columnAlignments: List<Alignment> = emptyList(),
    /**
     * The fill behind the table. When set, the end fades into it while more columns wait off to
     * the side, and a frozen first column is filled with it. Unspecified: neither.
     */
    edgeColor: Color = Color.Unspecified,
    /**
     * Keep the first column in place while the rest scroll under it, so the row labels stay in
     * view. Only when the table is wider than its box and the column is under 40% of it.
     */
    frozenFirstColumn: Boolean = false,
    /**
     * A control pinned at the end of the header row (the full-screen button). The last column keeps
     * [headerActionWidth] of room at its end, so at rest or scrolled to the end it covers no text.
     */
    headerAction: (@Composable () -> Unit)? = null,
    headerActionWidth: Dp = 44.dp,
) {
    val hScroll = rememberScrollState()
    val surfaceContainer = MaterialTheme.colorScheme.surfaceContainer
    val edge = edgeColor
    val ruleColor = (cellBorder?.brush as? androidx.compose.ui.graphics.SolidColor)?.value ?: MaterialTheme.colorScheme.outlineVariant

    BoxWithConstraints(
        modifier = modifier
            .clip(shape)
            .then(
                if (outerBorder != null) Modifier.border(outerBorder, shape) else Modifier
            )
            .semantics {
                isTraversalGroup = true
                collectionInfo = CollectionInfo(
                    rowCount = rows.size + 1,
                    columnCount = max(headers.size, rows.maxOfOrNull { it.size } ?: 0)
                )
            }
    ) {
        // 捕获滚动视口的可用宽度，用于在内容较窄时把列宽拉伸铺满
        val viewportMaxWidth = constraints.maxWidth

        Box(modifier = Modifier.horizontalScroll(hScroll)) {
            SubcomposeLayout { constraints ->
            val columnCount = max(headers.size, rows.maxOfOrNull { it.size } ?: 0)
            val rowCount = rows.size
            if (columnCount == 0) return@SubcomposeLayout layout(0, 0) {}

            // ---------- 参数 & 中间结果容器 ----------
            val infinity = Constraints.Infinity
            val unbounded = Constraints(0, infinity, 0, infinity)
            val minWidthsPx = IntArray(columnCount) { i -> columnMinWidths.getOrNull(i)?.roundToPx() ?: 0 }
            val maxWidthsPx = IntArray(columnCount) { i -> columnMaxWidths.getOrNull(i)?.roundToPx() ?: Int.MAX_VALUE }
            val colWidths = IntArray(columnCount) { 0 }
            val headerP1 = arrayOfNulls<Placeable>(columnCount)
            val bodyP1 = arrayOfNulls<Placeable>(rowCount * columnCount)
            val ltr = layoutDirection == LayoutDirection.Ltr
            val lastColumn = columnCount - 1
            // The last column's room for the pinned header action.
            fun endRoom(c: Int): Dp = if (headerAction != null && c == lastColumn) headerActionWidth else 0.dp

            // ---------- 第一阶段：自然尺寸测量（估列宽、算行高） ----------
            fun subcomposeHeaderOnce(c: Int): Placeable {
                val measurables = subcompose("h1_$c") {
                    CellBox(
                        padding = cellPadding,
                        border = cellBorder,
                        bottomRuleOnly = horizontalRulesOnly,
                        background = headerBackground,
                        alignment = columnAlignments.getOrNull(c) ?: cellAlignment,
                        extraEnd = endRoom(c),
                        modifier = Modifier.clearAndSetSemantics {}
                    ) {
                        headers.getOrNull(c)?.invoke()
                    }
                }
                val constraints = if (maxWidthsPx[c] != Int.MAX_VALUE) {
                    Constraints(0, maxWidthsPx[c], 0, infinity)
                } else {
                    unbounded
                }
                val p = measurables.first().measure(constraints)
                colWidths[c] = max(colWidths[c], max(p.width, minWidthsPx[c])).coerceAtMost(maxWidthsPx[c])
                return p
            }

            fun subcomposeBodyOnce(r: Int, c: Int): Placeable {
                val bg = if (zebraStriping && r % 2 == 1) surfaceContainer else Color.Transparent
                val measurables = subcompose("b1_${r}_$c") {
                    CellBox(
                        padding = cellPadding,
                        border = cellBorder,
                        bottomRuleOnly = horizontalRulesOnly,
                        background = bg,
                        alignment = columnAlignments.getOrNull(c) ?: cellAlignment,
                        extraEnd = endRoom(c),
                        modifier = Modifier.clearAndSetSemantics {}
                    ) {
                        rows[r].getOrNull(c)?.invoke()
                    }
                }
                val constraints = if (maxWidthsPx[c] != Int.MAX_VALUE) {
                    Constraints(0, maxWidthsPx[c], 0, infinity)
                } else {
                    unbounded
                }
                val p = measurables.first().measure(constraints)
                colWidths[c] = max(colWidths[c], max(p.width, minWidthsPx[c])).coerceAtMost(maxWidthsPx[c])
                return p
            }

            for (c in 0 until columnCount) headerP1[c] = subcomposeHeaderOnce(c)
            for (r in 0 until rowCount) for (c in 0 until columnCount) bodyP1[r * columnCount + c] =
                subcomposeBodyOnce(r, c)

            val rowHeights = IntArray(rowCount) { r ->
                var h = 0
                for (c in 0 until columnCount) {
                    h = max(h, bodyP1[r * columnCount + c]!!.height)
                }
                h
            }
            val headerHeight = headerP1.maxOf { it?.height ?: 0 }

            // ---------- 列宽拉伸：内容较窄时按比例铺满视口宽度 ----------
            val naturalWidth = colWidths.sum()
            val boundedViewport = viewportMaxWidth != Constraints.Infinity
            // The row labels stay put while the rest scroll under them; only worth it when the
            // table scrolls and the labels leave most of the width to the other columns.
            val freeze = frozenFirstColumn && edge.isSpecified && ltr && boundedViewport &&
                shouldFreezeFirstColumn(columnCount, colWidths[0], naturalWidth, viewportMaxWidth)
            if (stretchToFillWidth &&
                viewportMaxWidth != Constraints.Infinity &&
                viewportMaxWidth > naturalWidth &&
                naturalWidth > 0
            ) {
                val extra = viewportMaxWidth - naturalWidth
                var distributed = 0
                for (c in 0 until columnCount) {
                    val add = if (c == columnCount - 1) {
                        extra - distributed
                    } else {
                        (extra.toLong() * colWidths[c] / naturalWidth).toInt()
                    }
                    colWidths[c] += add
                    distributed += add
                }
            }

            // ---------- 第二阶段：固定列宽 + 统一行高重新测量 ----------
            fun constraintsFor(colWidth: Int, minH: Int): Constraints {
                val safeColWidth = colWidth.coerceAtLeast(0)
                val safeMinH = minH.coerceAtLeast(0)
                return Constraints(
                    minWidth = safeColWidth,
                    maxWidth = safeColWidth,
                    minHeight = safeMinH,
                    maxHeight = infinity,
                )
            }

            // The frozen column's edge: a hairline that shows once something has scrolled under it.
            val edgeRampPx = FROZEN_EDGE_RAMP.toPx()
            val frozenEdge: (() -> Float)? = if (freeze) {
                { (hScroll.value / edgeRampPx).coerceIn(0f, 1f) }
            } else {
                null
            }
            val headerPlaceables = Array(columnCount) { c ->
                val measurables = subcompose("h2_$c") {
                    CellBox(
                        padding = cellPadding,
                        border = cellBorder,
                        bottomRuleOnly = horizontalRulesOnly,
                        background = if (freeze && c == 0) edge else headerBackground,
                        alignment = columnAlignments.getOrNull(c) ?: cellAlignment,
                        extraEnd = endRoom(c),
                        endRule = if (c == 0) frozenEdge else null,
                        endRuleColor = ruleColor,
                        modifier = Modifier.semantics {
                            heading()
                            traversalIndex = c.toFloat()
                            collectionItemInfo = CollectionItemInfo(
                                rowIndex = 0,
                                rowSpan = 1,
                                columnIndex = c,
                                columnSpan = 1
                            )
                        }
                    ) {
                        headers.getOrNull(c)?.invoke()
                    }
                }
                measurables.first().measure(constraintsFor(colWidths[c], headerHeight))
            }

            val bodyPlaceables = Array(rowCount * columnCount) { i ->
                val r = i / columnCount
                val c = i % columnCount
                val bg = when {
                    // Opaque, so the columns scrolling under it do not show through.
                    freeze && c == 0 -> edge
                    zebraStriping && r % 2 == 1 -> surfaceContainer
                    else -> Color.Transparent
                }
                val measurables = subcompose("b2_${r}_$c") {
                    CellBox(
                        padding = cellPadding,
                        border = cellBorder,
                        bottomRuleOnly = horizontalRulesOnly,
                        background = bg,
                        alignment = columnAlignments.getOrNull(c) ?: cellAlignment,
                        extraEnd = endRoom(c),
                        endRule = if (c == 0) frozenEdge else null,
                        endRuleColor = ruleColor,
                        modifier = Modifier.semantics {
                            traversalIndex = ((r + 1) * columnCount + c).toFloat()
                            collectionItemInfo = CollectionItemInfo(
                                rowIndex = r + 1,
                                rowSpan = 1,
                                columnIndex = c,
                                columnSpan = 1
                            )
                        }
                    ) {
                        rows[r].getOrNull(c)?.invoke()
                    }
                }
                measurables.first().measure(constraintsFor(colWidths[c], rowHeights[r]))
            }

            val tableWidth = colWidths.sum()
            val tableHeight = headerHeight + rowHeights.sum()
            val finalWidth = tableWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
            val finalHeight = tableHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
            // Pinned pieces follow the viewport's end; they only pin left to right, where the
            // scroll offset reads plainly. Right to left they sit at the table's end.
            val pin = ltr && boundedViewport
            val scrolls = boundedViewport && tableWidth > viewportMaxWidth

            // The end fade: more columns wait off to the side. Its strength follows the scroll left.
            val fade = if (edge.isSpecified && pin && scrolls) {
                val fadePx = END_FADE_WIDTH.roundToPx()
                subcompose("end_fade") {
                    Box(
                        modifier = Modifier.drawBehind {
                            val remaining = (hScroll.maxValue - hScroll.value).toFloat()
                            val strength = (remaining / size.width.coerceAtLeast(1f)).coerceIn(0f, 1f)
                            if (strength > 0f) {
                                drawRect(
                                    Brush.horizontalGradient(
                                        listOf(edge.copy(alpha = 0f), edge.copy(alpha = edge.alpha * strength))
                                    )
                                )
                            }
                        }
                    )
                }.first().measure(Constraints.fixed(fadePx, finalHeight.coerceAtLeast(0)))
            } else {
                null
            }

            val action = if (headerAction != null && headerHeight > 0) {
                val actionPx = headerActionWidth.roundToPx()
                subcompose("header_action") {
                    Box(
                        modifier = Modifier.then(
                            if (edge.isSpecified) {
                                // A short scrim, so a header that runs under the button fades out.
                                Modifier.background(
                                    Brush.horizontalGradient(
                                        0f to edge.copy(alpha = 0f),
                                        0.35f to edge,
                                        1f to edge,
                                    )
                                )
                            } else {
                                Modifier
                            }
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        headerAction()
                    }
                }.first().measure(Constraints.fixed(actionPx, headerHeight))
            } else {
                null
            }

            // ---------- 放置 ----------
            layout(finalWidth, finalHeight) {
                // Read here, in placement, so a scroll moves the pinned pieces without measuring again.
                // Only a table with something pinned reads it, so a plain table does not re-place on scroll.
                val scroll = if (pin && (freeze || fade != null || action != null)) hScroll.value else 0
                val viewportEnd = if (pin) minOf(finalWidth, scroll + viewportMaxWidth) else finalWidth
                var x = 0
                for (c in 0 until columnCount) {
                    if (freeze && c == 0) {
                        headerPlaceables[c].placeRelative(scroll, 0, zIndex = 1f)
                    } else {
                        headerPlaceables[c].placeRelative(x, 0)
                    }
                    x += colWidths[c]
                }
                var y = headerHeight
                for (r in 0 until rowCount) {
                    x = 0
                    for (c in 0 until columnCount) {
                        if (freeze && c == 0) {
                            bodyPlaceables[r * columnCount + c].placeRelative(scroll, y, zIndex = 1f)
                        } else {
                            bodyPlaceables[r * columnCount + c].placeRelative(x, y)
                        }
                        x += colWidths[c]
                    }
                    y += rowHeights[r]
                }
                if (fade != null) fade.placeRelative(viewportEnd - fade.width, 0, zIndex = 2f)
                if (action != null) action.placeRelative(viewportEnd - action.width, 0, zIndex = 3f)
            }
            }
        }
    }
}

/** How far the rest of a table scrolls before the frozen column's edge rule is fully drawn. */
private val FROZEN_EDGE_RAMP = 8.dp

/** The width of the fade at a scrolling table's end. */
private val END_FADE_WIDTH = 28.dp

/**
 * Whether a table's first column ([firstWidth]) is worth freezing: it has other columns, it is
 * wider ([naturalWidth]) than its box ([viewportWidth]) so it scrolls, and the frozen column
 * leaves at least 60% of the box to the columns that scroll.
 */
internal fun shouldFreezeFirstColumn(columnCount: Int, firstWidth: Int, naturalWidth: Int, viewportWidth: Int): Boolean =
    columnCount > 1 && viewportWidth > 0 && naturalWidth > viewportWidth && firstWidth <= viewportWidth * 0.4f

@Composable
private fun CellBox(
    padding: Dp,
    border: BorderStroke?,
    background: Color,
    alignment: Alignment,
    modifier: Modifier = Modifier,
    bottomRuleOnly: Boolean = false,
    /** Room after the content at the cell's end (the last column's room for a pinned header action). */
    extraEnd: Dp = 0.dp,
    /** The strength (0..1) of a rule down the cell's end, read when drawn; null draws none. */
    endRule: (() -> Float)? = null,
    endRuleColor: Color = Color.Unspecified,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .then(if (background != Color.Transparent) Modifier.background(background) else Modifier)
            .then(
                if (endRule != null) {
                    Modifier.drawWithContent {
                        drawContent()
                        val strength = endRule()
                        if (strength > 0f) {
                            val w = 1.dp.toPx()
                            drawLine(
                                endRuleColor.copy(alpha = endRuleColor.alpha * strength),
                                androidx.compose.ui.geometry.Offset(size.width - w / 2, 0f),
                                androidx.compose.ui.geometry.Offset(size.width - w / 2, size.height),
                                strokeWidth = w,
                            )
                        }
                    }
                } else {
                    Modifier
                }
            )
            .then(
                when {
                    border == null -> Modifier
                    bottomRuleOnly -> {
                        val ruleColor = (border.brush as? androidx.compose.ui.graphics.SolidColor)?.value ?: Color.Gray
                        Modifier.drawBehind {
                            val w = border.width.toPx()
                            drawLine(
                                ruleColor,
                                androidx.compose.ui.geometry.Offset(0f, size.height - w / 2),
                                androidx.compose.ui.geometry.Offset(size.width, size.height - w / 2),
                                strokeWidth = w,
                            )
                        }
                    }
                    else -> Modifier.border(border)
                }
            )
            .padding(padding)
            .padding(end = extraEnd),
        contentAlignment = alignment,
    ) {
        content()
    }
}

// -------------------- 示例 --------------------
@Preview(showBackground = true)
@Composable
private fun DataTablePreview() {
    CompositionLocalProvider(LocalSettings provides Settings()) {
        Surface {
            val headers = listOf<@Composable () -> Unit>(
                { Text("Semester", style = MaterialTheme.typography.labelLarge) },
                { Text("Attendance", style = MaterialTheme.typography.labelLarge) },
                { Text("Notes / Example", style = MaterialTheme.typography.labelLarge) },
            )

            val rows = listOf<List<@Composable () -> Unit>>(
                listOf<@Composable () -> Unit>(
                    { Text("Fall 2024") },
                    { Text("Excellent", style = MaterialTheme.typography.bodyMedium) },
                    { Text("x² + y² = 1") },
                ),
                listOf(
                    { Text("Fall 2024") },
                    { Text("Good", style = MaterialTheme.typography.bodyMedium) },
                    { Text("∑ k = n(n+1)/2", maxLines = 2, overflow = TextOverflow.Ellipsis) },
                ),
                listOf(
                    { Text("Fall 2024") },
                    { Text("Fair", style = MaterialTheme.typography.bodyMedium) },
                    { MarkdownBlock("这行更高会把整行拉齐! 这是一个很长的文本用来测试换行功能!  \n>haha") },
                ),
            )

            DataTable(
                headers = headers,
                rows = rows,
                columnMinWidths = listOf(60.dp, 100.dp, 80.dp),
                columnMaxWidths = listOf(120.dp, 100.dp, 200.dp),
                zebraStriping = false,
            )
        }
    }
}
