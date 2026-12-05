package me.rerere.rikkahub.ui.components.richtext

import android.content.ClipData
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Download04
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.table.DataTable
import me.rerere.rikkahub.ui.components.ui.rememberAppHaptics
import kotlin.time.Clock

/** Which way a sorted column runs. */
internal enum class TableSortDirection { Ascending, Descending }

/** The column a table is sorted by, and which way. */
internal data class TableSort(val column: Int, val direction: TableSortDirection)

/** A tap on a column header: a new column sorts ascending, then descending, then back to as written. */
internal fun nextTableSort(current: TableSort?, column: Int): TableSort? = when {
    current == null || current.column != column -> TableSort(column, TableSortDirection.Ascending)
    current.direction == TableSortDirection.Ascending -> TableSort(column, TableSortDirection.Descending)
    else -> null
}

/** A cell's text without the Markdown marks that would sort it out of place (`**`, backticks, `~~`). */
internal fun tableSortText(cell: String): String =
    cell.filterNot { it == '*' || it == '`' || it == '~' }.trim()

/**
 * A number cell's value for sorting: signs (including the typographic minus), a currency mark,
 * thousands commas and spaces, a trailing % or k / M / B. Null when it is not a number.
 */
internal fun tableSortNumber(cell: String): Double? {
    var text = tableSortText(cell)
        .replace('−', '-')
        .filterNot { it == ',' || it.isWhitespace() || it == ' ' }
    if (text.isEmpty()) return null
    var sign = 1.0
    if (text[0] == '-' || text[0] == '+') {
        if (text[0] == '-') sign = -sign
        text = text.substring(1)
    }
    text = text.trimStart('$', '€', '£', '¥', '₼')
    if (text.startsWith('-')) {
        sign = -sign
        text = text.substring(1)
    }
    var scale = 1.0
    when (text.lastOrNull()) {
        '%' -> text = text.dropLast(1)
        'k', 'K' -> { scale = 1e3; text = text.dropLast(1) }
        'm', 'M' -> { scale = 1e6; text = text.dropLast(1) }
        'b', 'B' -> { scale = 1e9; text = text.dropLast(1) }
    }
    val value = text.toDoubleOrNull() ?: return null
    return sign * value * scale
}

/**
 * [rows] in [sort]'s order (as written for null). A number column sorts by value, any other by
 * its text ignoring case; equal cells keep their written order, and blank cells (or words in a
 * number column) always come last.
 */
internal fun sortTableRows(rows: List<List<String>>, sort: TableSort?, numeric: Boolean): List<List<String>> {
    if (sort == null) return rows
    val column = sort.column
    val descending = sort.direction == TableSortDirection.Descending
    val (filled, blank) = rows.partition { it.getOrNull(column).orEmpty().isNotBlank() }
    val ordered = if (numeric) {
        val valued = filled.map { it to tableSortNumber(it.getOrNull(column).orEmpty()) }
        val (numbers, words) = valued.partition { it.second != null }
        val byValue = compareBy<Pair<List<String>, Double?>> { it.second ?: 0.0 }
        numbers.sortedWith(if (descending) byValue.reversed() else byValue).map { it.first } + words.map { it.first }
    } else {
        val byText = compareBy<List<String>, String>(String.CASE_INSENSITIVE_ORDER) { tableSortText(it.getOrNull(column).orEmpty()) }
        filled.sortedWith(if (descending) byText.reversed() else byText)
    }
    return ordered + blank
}

/**
 * A reply's table opened full screen: every row, the first column held in place, and a tap on a
 * column's header sorts by it (again for the other way, a third time back to as written). Copy
 * and Save as CSV live here now that the table in the reply has no toolbar.
 */
@Composable
internal fun TableViewerSheet(
    headerCells: List<String>,
    rows: List<List<String>>,
    numericColumns: List<Boolean>,
    tableMarkdown: String,
    onDismiss: () -> Unit,
) {
    var sort by remember { mutableStateOf<TableSort?>(null) }
    val shownRows = remember(rows, sort, numericColumns) {
        sortTableRows(rows, sort, numericColumns.getOrElse(sort?.column ?: -1) { false })
    }
    val columnCount = numericColumns.size
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberAppHaptics()
    val page = MaterialTheme.colorScheme.background
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    val saveCsv = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val csv = buildTableCsv(headerCells, shownRows)
        scope.launch {
            // Off the main thread, with a byte order mark so spreadsheet apps read non-Latin text,
            // and a message either way.
            val saved = withContext(Dispatchers.IO) {
                try {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(csvBytes(csv)) } != null
                } catch (e: Exception) {
                    Log.w("TableViewerSheet", "csv save failed", e)
                    false
                }
            }
            android.widget.Toast.makeText(
                context,
                if (saved) R.string.table_csv_saved else R.string.table_csv_save_failed,
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    val cellStyle = tableCellStyle()
    val headerStyle = tableHeaderStyle(cellStyle)
    val headers = List(columnCount) { c ->
        @Composable {
            val label = tableSortText(headerCells.getOrNull(c).orEmpty())
            val sortedHere = sort?.column == c
            Row(
                modifier = Modifier.clickable(
                    onClickLabel = stringResource(R.string.table_sort_by, label),
                    role = Role.Button,
                ) {
                    haptics.tick()
                    sort = nextTableSort(sort, c)
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TableCellBox(rightAligned = numericColumns[c]) {
                    MarkdownBlock(content = headerCells.getOrNull(c).orEmpty(), style = headerStyle)
                }
                if (sortedHere) {
                    Icon(
                        imageVector = if (sort?.direction == TableSortDirection.Descending) HugeIcons.ArrowDown01 else HugeIcons.ArrowUp01,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .size(14.dp),
                    )
                }
            }
        }
    }
    val body = shownRows.map { row ->
        List(columnCount) { c ->
            @Composable {
                TableCellBox(rightAligned = numericColumns[c]) {
                    MarkdownBlock(content = row.getOrNull(c).orEmpty(), style = cellStyle)
                }
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(color = page, modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.table),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = pluralStringResource(R.plurals.table_viewer_rows, rows.size, rows.size) +
                                " · " + stringResource(R.string.table_viewer_sort_hint),
                            style = MaterialTheme.typography.labelMedium,
                            color = muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = {
                            scope.launch {
                                // Markdown for text apps, an HTML table that Sheets, Excel and Docs paste as cells.
                                clipboard.setClipEntry(
                                    ClipEntry(ClipData.newHtmlText("table", tableMarkdown, buildTableHtml(headerCells, shownRows))),
                                )
                                android.widget.Toast.makeText(context, R.string.copied, android.widget.Toast.LENGTH_SHORT).show()
                            }
                        },
                    ) {
                        Icon(HugeIcons.Copy01, contentDescription = stringResource(R.string.accessibility_copy_table), tint = muted)
                    }
                    IconButton(
                        onClick = {
                            saveCsv.launch("table_${Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())}.csv")
                        },
                    ) {
                        Icon(HugeIcons.Download04, contentDescription = stringResource(R.string.accessibility_download_table), tint = muted)
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.code_viewer_close), tint = muted)
                    }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(start = 12.dp, end = 12.dp, bottom = 24.dp),
                ) {
                    DataTable(
                        headers = headers,
                        rows = body,
                        cellPadding = 0.dp,
                        cellBorder = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                        headerBackground = page,
                        columnMinWidths = List(columnCount) { 72.dp },
                        columnMaxWidths = List(columnCount) { 320.dp },
                        outerBorder = null,
                        shape = RectangleShape,
                        horizontalRulesOnly = true,
                        columnAlignments = tableColumnAlignments(numericColumns),
                        edgeColor = page,
                        frozenFirstColumn = true,
                    )
                }
            }
        }
    }
}
