package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.components.ui.AppTextField
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.CodeBlockColors
import me.rerere.highlight.CodeHighlightText
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Download04

/** True inside a reply that is still being written (set by the chat message). */
val LocalReplyStreaming = androidx.compose.runtime.compositionLocalOf { false }

/** Lines of [lines] that contain [query] (any case); none for a blank query. */
internal fun codeSearchMatches(lines: List<String>, query: String): List<Int> {
    val q = query.trim()
    if (q.isEmpty()) return emptyList()
    return lines.indices.filter { lines[it].contains(q, ignoreCase = true) }
}

/** While a block is still being written, past this many lines only its tail shows. */
internal const val LIVE_CODE_LINES = 12

/** How many of the newest lines a block still being written shows. */
internal const val LIVE_CODE_TAIL = 8

/** The newest lines of a block still being written, and how many it has so far. */
internal fun liveCodeTail(lines: List<String>, tail: Int = LIVE_CODE_TAIL): Pair<List<String>, Int> {
    // The last line is the one being typed; a trailing empty line is not counted.
    val written = if (lines.lastOrNull()?.isEmpty() == true) lines.dropLast(1) else lines
    return written.takeLast(tail) to written.size
}

/**
 * A code block opened full screen: every line numbered, a search that jumps from match to
 * match (the line in view lights up), Copy and Save. Wraps long lines so nothing hides off to
 * the side.
 */
@Composable
internal fun CodeViewerDialog(
    code: String,
    language: String,
    colors: CodeBlockColors,
    onCopy: () -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val lines = remember(code) { code.lines() }
    var query by remember { mutableStateOf("") }
    val matches = remember(lines, query) { codeSearchMatches(lines, query) }
    var current by remember(matches) { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    LaunchedEffect(matches, current) {
        matches.getOrNull(current)?.let { listState.animateScrollToItem((it - 3).coerceAtLeast(0)) }
    }
    val numberWidth = lines.size.toString().length
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(color = colors.background, modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 6.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = language.ifBlank { stringResource(R.string.code_viewer_plain) },
                            style = MaterialTheme.typography.titleMedium,
                            color = colors.headerText,
                        )
                        Text(
                            text = stringResource(R.string.code_viewer_lines, lines.size.toString()),
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.lineNumber,
                        )
                    }
                    IconButton(onClick = onCopy) {
                        Icon(HugeIcons.Copy01, contentDescription = stringResource(R.string.code_block_copy), tint = colors.headerText)
                    }
                    IconButton(onClick = onSave) {
                        Icon(HugeIcons.Download04, contentDescription = stringResource(R.string.chat_page_save), tint = colors.headerText)
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(HugeIcons.Cancel01, contentDescription = stringResource(R.string.code_viewer_close), tint = colors.headerText)
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    AppTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text(stringResource(R.string.code_viewer_search)) },
                        singleLine = true,
                        shape = RoundedCornerShape(50),
                    )
                    if (query.isNotBlank()) {
                        Text(
                            text = if (matches.isEmpty()) {
                                stringResource(R.string.code_viewer_no_match)
                            } else {
                                stringResource(R.string.code_viewer_match, (current + 1).toString(), matches.size.toString())
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.lineNumber,
                            modifier = Modifier.padding(horizontal = 8.dp),
                        )
                        IconButton(
                            onClick = { if (matches.isNotEmpty()) current = (current - 1 + matches.size) % matches.size },
                            enabled = matches.isNotEmpty(),
                        ) {
                            Icon(HugeIcons.ArrowUp01, contentDescription = stringResource(R.string.code_viewer_previous), tint = colors.headerText)
                        }
                        IconButton(
                            onClick = { if (matches.isNotEmpty()) current = (current + 1) % matches.size },
                            enabled = matches.isNotEmpty(),
                        ) {
                            Icon(HugeIcons.ArrowDown01, contentDescription = stringResource(R.string.code_viewer_next), tint = colors.headerText)
                        }
                    }
                }
                val hit = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f)
                val hitNow = MaterialTheme.colorScheme.primary.copy(alpha = 0.24f)
                SelectionContainer(modifier = Modifier.weight(1f)) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 12.dp, end = 12.dp, bottom = 24.dp),
                    ) {
                        itemsIndexed(lines) { index, line ->
                            val background = when {
                                matches.getOrNull(current) == index -> hitNow
                                index in matches -> hit
                                else -> Color.Transparent
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(background, RoundedCornerShape(4.dp))
                                    .padding(vertical = 1.dp),
                            ) {
                                Text(
                                    text = (index + 1).toString().padStart(numberWidth, ' '),
                                    fontSize = 12.sp,
                                    lineHeight = 19.sp,
                                    fontFamily = JetbrainsMono,
                                    color = colors.lineNumber,
                                    softWrap = false,
                                    modifier = Modifier.padding(end = 10.dp),
                                )
                                CodeHighlightText(
                                    code = line,
                                    language = language,
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    colors = colors.palette,
                                    overflow = TextOverflow.Visible,
                                    softWrap = true,
                                    fontFamily = JetbrainsMono,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The tail of a block still being written, under a fade: the page stays calm while it streams. */
@Composable
internal fun LiveCodeTail(
    lines: List<String>,
    language: String,
    colors: CodeBlockColors,
    textStyle: androidx.compose.ui.text.TextStyle,
) {
    val (tail, count) = remember(lines) { liveCodeTail(lines) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.code_live_writing, count.toString()),
            style = MaterialTheme.typography.labelMedium,
            color = colors.lineNumber,
        )
        Box {
            CodeHighlightText(
                code = tail.joinToString("\n"),
                language = language,
                fontSize = textStyle.fontSize,
                lineHeight = textStyle.lineHeight,
                colors = colors.palette,
                overflow = TextOverflow.Clip,
                softWrap = false,
                fontFamily = JetbrainsMono,
                modifier = Modifier.fillMaxWidth(),
            )
            // The older lines fade out at the top.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .size(height = 28.dp, width = 0.dp)
                    .background(
                        androidx.compose.ui.graphics.Brush.verticalGradient(
                            listOf(colors.background, colors.background.copy(alpha = 0f)),
                        ),
                    ),
            )
        }
    }
}
