package me.rerere.rikkahub.ui.components.richtext
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.text.font.FontWeight
import me.rerere.hugeicons.stroke.WebDesign01
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppDropdownMenu
import me.rerere.rikkahub.ui.components.ui.AppMenuItem
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalContentColor
import me.rerere.hugeicons.stroke.MoreHorizontal
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.AppSecondaryButton
import me.rerere.hugeicons.stroke.ArrowExpand01

import android.content.ClipData
import android.net.Uri
import android.util.Log
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import me.rerere.highlight.HighlightTextColorPalette
import me.rerere.highlight.buildHighlightText
import me.rerere.highlight.CodeHighlightText
import me.rerere.highlight.CodeHighlighter
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.BookmarkAdd01
import me.rerere.hugeicons.stroke.BookmarkCheck01
import me.rerere.hugeicons.stroke.Code
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.View
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.repository.ArtifactRepository
import me.rerere.rikkahub.ui.components.webview.WebView
import me.rerere.rikkahub.ui.components.webview.WebViewContentCache
import me.rerere.rikkahub.ui.components.webview.rememberWebViewState
import me.rerere.rikkahub.ui.components.webview.webViewOriginHost
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.modifier.onClick
import me.rerere.rikkahub.ui.theme.AtomOneDarkPalette
import me.rerere.rikkahub.ui.theme.AtomOneLightPalette
import me.rerere.rikkahub.ui.theme.JetbrainsMono
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.ui.theme.resolveCodeBlockColors
import me.rerere.rikkahub.utils.toDp
import kotlin.time.Clock
import org.koin.compose.koinInject

private const val TAG = "HighlightCodeBlock"
private val PREVIEWABLE_LANGUAGES = setOf("html", "svg")

@Composable
fun HighlightCodeBlock(
    code: String,
    language: String,
    modifier: Modifier = Modifier,
    completeCodeBlock: Boolean = true,
    style: TextStyle? = TextStyle(
        fontSize = 13.sp,
        lineHeight = 20.sp,
    ),
) {
    val darkMode = LocalDarkMode.current
    // Read at composition: `.current` is a @Composable read and the save
    // runs inside a coroutine launched from the click.
    val conversationId = me.rerere.rikkahub.ui.context.LocalConversationId.current
    val colorScheme = MaterialTheme.colorScheme
    val surfaces = MaterialTheme.appSurfaces
    val codeColors = remember(darkMode, colorScheme, surfaces) {
        resolveCodeBlockColors(
            colorScheme, darkMode,
            background = surfaces.codeBlock, headerBackground = surfaces.codeBlock, warm = surfaces.warmCode,
        )
    }
    val scrollState = rememberScrollState()
    val clipboardManager = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val navController = LocalNavController.current
    val context = LocalContext.current
    val settings = LocalSettings.current
    val normalizedLanguage = remember(language) { language.lowercase() }
    val replyStreaming = LocalReplyStreaming.current
    // B3 - while its reply is being written a block is ONE thing, its live view (newest lines), even
    // after its fence closes. It becomes its finished form (first lines, page card, diagram) when the
    // reply ends, in one animated beat, instead of swapping head for tail and back mid-reply.
    val live = replyStreaming
    val canInlinePreview = completeCodeBlock && !live && normalizedLanguage in PREVIEWABLE_LANGUAGES
    // U3 - a finished page or picture shows as a card; each block keeps its own choice to show
    // its code instead (the old switch rewrote one setting for every block in every chat).
    var showCode by androidx.compose.runtime.saveable.rememberSaveable(normalizedLanguage) { mutableStateOf(false) }

    // Artifacts v2 - previewable blocks save into the Artifacts gallery (hash-deduped);
    // the bookmark icon latches when this document is already saved (from here or the
    // tool preview sheet, both store the raw document so the dedupe converges).
    val artifactRepository = koinInject<ArtifactRepository>()
    var artifactSaved by remember(canInlinePreview) { mutableStateOf(false) }
    var savedArtifact by remember(canInlinePreview) { mutableStateOf<me.rerere.rikkahub.data.db.entity.ArtifactEntity?>(null) }
    LaunchedEffect(canInlinePreview, code) {
        val saved = if (canInlinePreview) artifactRepository.findByContent(code) else null
        artifactSaved = saved != null
        savedArtifact = saved
    }
    val saveArtifact: () -> Unit = {
        scope.launch {
            savedArtifact = artifactRepository.save(
                kind = normalizedLanguage,
                content = code,
                source = "chat",
                // Without this the save is unattributable and
                // the chat's own artifact list can never show it.
                conversationId = conversationId,
            )
            artifactSaved = true
        }
    }

    // Phase 10 R9g: same class - the setting was a remember key, so toggling it anywhere
    // reset this block's manual expansion. Derive once, follow the setting via effect.
    // Long blocks fold even with auto-collapse off (past 40 lines); with it on, past 10.
    val foldLimit = codeFoldLimit(settings.displaySetting.codeBlockAutoCollapse)
    var isExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(settings.displaySetting.codeBlockAutoCollapse) {
        isExpanded = false
    }
    val autoWrap = settings.displaySetting.codeBlockAutoWrap
    val showLineNumbers = settings.displaySetting.showLineNumbers
    var showViewer by remember { mutableStateOf(false) }

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri: Uri? ->
        uri?.let {
            scope.launch(Dispatchers.IO) {
                try {
                    context.contentResolver.openOutputStream(it, "wt")?.use { outputStream ->
                        outputStream.write(code.toByteArray(Charsets.UTF_8))
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "HighlightCodeBlock: failed to save code to document", e)
                }
            }
        }
    }

    val liveLines = remember(code) { liveCodeLines(code) }
    val writtenLines = liveLines.size
    // U3 - while a page or picture is still being written, its header says how far it got; so does
    // any block in its live view, in the header row (a closed one says how long it is once it is
    // longer than the window).
    val buildingLabel = when {
        !completeCodeBlock && normalizedLanguage in PREVIEWABLE_LANGUAGES ->
            pluralStringResource(R.plurals.artifact_building, writtenLines, language.uppercase(), writtenLines)

        // The language as written, like the header's label ("kotlin"), not shouted.
        live && !completeCodeBlock ->
            pluralStringResource(R.plurals.code_block_writing, writtenLines, language, writtenLines)

        live && writtenLines > LIVE_CODE_ROWS ->
            language + " · " + pluralStringResource(R.plurals.artifact_lines, writtenLines, writtenLines)

        else -> null
    }
    if (showViewer) {
        CodeViewerDialog(
            code = code,
            language = language,
            colors = codeColors,
            onCopy = {
                scope.launch { clipboardManager.setClipEntry(ClipEntry(ClipData.newPlainText("code", code))) }
            },
            onSave = { createDocumentLauncher.launch(codeFileName(language)) },
            onDismiss = { showViewer = false },
        )
    }
    // One height for the whole block, animated: it grows a row at a time while written, and turns
    // into its finished form (first lines, page card, diagram) when the reply ends in one beat.
    // (This replaced a size animation on every line of the code text.)
    GlideViewport(
        maxHeight = Dp.Infinity,
        modifier = modifier,
        anchorEnd = false,
        animateHeight = true,
        mode = null,
    ) {
        if (canInlinePreview && !showCode) {
            val saved = savedArtifact
            ArtifactBlockCard(
                code = code,
                language = normalizedLanguage,
                version = saved?.version,
                saved = artifactSaved,
                onOpen = {
                    scope.launch {
                        val content = me.rerere.rikkahub.ui.pages.webview.codePreviewDocument(code = code, language = normalizedLanguage)
                        val contentId = withContext(Dispatchers.IO) { WebViewContentCache.store(context.cacheDir, content) }
                        navController.navigate(Screen.WebView(contentId = contentId, storageHost = webViewOriginHost(contentId)))
                    }
                },
                onSave = saveArtifact,
                onShowCode = { showCode = true },
                // A saved page gives the gallery its picture, once.
                onThumbnailReady = saved?.let { artifact ->
                    { view ->
                        scope.launch {
                            val missing = withContext(Dispatchers.IO) {
                                me.rerere.rikkahub.ui.pages.artifact.ArtifactThumbs.fileFor(context, artifact.id) == null
                            }
                            if (missing) me.rerere.rikkahub.ui.pages.artifact.ArtifactThumbs.capture(context, artifact.id, view)
                        }
                    }
                },
            )
        } else {
            CodeBlockFrame(
                code = code,
                language = language,
                normalizedLanguage = normalizedLanguage,
                completeCodeBlock = completeCodeBlock,
                live = live,
                liveLines = liveLines,
                style = style,
                codeColors = codeColors,
                header = {
                    HighlightCodeActions(
                        language = language,
                        scope = scope,
                        clipboardManager = clipboardManager,
                        code = code,
                        createDocumentLauncher = createDocumentLauncher,
                        navController = navController,
                        completeCodeBlock = completeCodeBlock,
                        previewMode = false,
                        canInlinePreview = canInlinePreview,
                        headerTextColor = codeColors.headerText,
                        label = buildingLabel,
                        // Back to the card.
                        onTogglePreviewMode = { showCode = false },
                        onOpenViewer = if (completeCodeBlock || !replyStreaming) {
                            { showViewer = true }
                        } else {
                            null
                        },
                        artifactSaved = artifactSaved,
                        onSaveArtifact = saveArtifact,
                    )
                },
                isExpanded = isExpanded,
                onToggleExpanded = { isExpanded = !isExpanded },
                foldLimit = foldLimit,
                autoWrap = autoWrap,
                showLineNumbers = showLineNumbers,
                fontSizeRatio = settings.displaySetting.fontSizeRatio,
                scrollState = scrollState,
            )
        }
    }
}

/**
 * The code form of a block: header row, then its live view while its reply is written ([live]),
 * else its first lines with "Show N more" (or its diagram, for a finished Mermaid block).
 */
@Composable
private fun CodeBlockFrame(
    code: String,
    language: String,
    normalizedLanguage: String,
    completeCodeBlock: Boolean,
    live: Boolean,
    liveLines: List<String>,
    style: TextStyle?,
    codeColors: me.rerere.rikkahub.ui.theme.CodeBlockColors,
    header: @Composable () -> Unit,
    isExpanded: Boolean,
    onToggleExpanded: () -> Unit,
    foldLimit: Int,
    autoWrap: Boolean,
    showLineNumbers: Boolean,
    fontSizeRatio: Float,
    scrollState: ScrollState,
) {
    val colorPalette = codeColors.palette
    val surfaces = MaterialTheme.appSurfaces
    Column(
        modifier = Modifier
            .clip(MaterialTheme.shapes.medium)
            .background(codeColors.background)
            // A visible 1dp edge in every theme: the block's fill sits almost on the page's (1.1:1),
            // so without it the block had no edge. Tables use the same border.
            .border(1.dp, surfaces.cardBorder, MaterialTheme.shapes.medium),
    ) {
        val divider = surfaces.cardBorder
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(codeColors.headerBackground)
                .drawBehind {
                    val stroke = 1.dp.toPx()
                    drawLine(divider, Offset(0f, size.height - stroke / 2), Offset(size.width, size.height - stroke / 2), strokeWidth = stroke)
                }
                .heightIn(min = 40.dp)
                // The header's buttons carry their own 48dp targets, so the row needs no padding of its own.
                .padding(start = 14.dp, end = 2.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            header()
        }
        Column(
            modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 12.dp)
        ) {
            // Code follows the chat's font size setting like the rest of the reply.
            val textStyle = LocalTextStyle.current.merge(style).let {
                if (fontSizeRatio == 1f) it else it.copy(fontSize = it.fontSize * fontSizeRatio, lineHeight = it.lineHeight * fontSizeRatio)
            }
            when {
                live -> {
                    // B3 - one presentation while written: a window on the newest lines that grows to
                    // LIVE_CODE_ROWS and then glides. It never swaps to the first lines mid-reply.
                    val rows = liveCodeRows(lineCount = liveLines.size, streaming = true, foldLimit = foldLimit)
                    LiveCodeView(
                        lines = liveLines,
                        rows = rows,
                        language = language,
                        textStyle = textStyle,
                        colors = codeColors,
                        showLineNumbers = showLineNumbers,
                    )
                }

                completeCodeBlock && normalizedLanguage == "mermaid" -> {
                    Mermaid(
                        code = code,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                else -> {
                    val codeLines = remember(code) { code.lines() }
                    val collapsedCode = remember(codeLines, foldLimit) { codeLines.take(foldLimit).joinToString("\n") }
                    val displayCode = if (isExpanded) code else collapsedCode
                    val displayLines = remember(displayCode) { displayCode.lines() }

                    // 如果显示行号且自动换行，需要逐行渲染以保持对齐
                    when {
                        showLineNumbers && autoWrap -> {
                            CodeBlockWithLineNumbersWrapped(
                                displayLines = displayLines,
                                language = language,
                                textStyle = textStyle,
                                colorPalette = colorPalette,
                                lineNumberColor = codeColors.lineNumber,
                            )
                        }
                        else -> {
                            CodeBlockDefault(
                                displayCode = displayCode,
                                displayLines = displayLines,
                                language = language,
                                textStyle = textStyle,
                                colorPalette = colorPalette,
                                autoWrap = autoWrap,
                                showLineNumbers = showLineNumbers,
                                scrollState = scrollState,
                                lineNumberColor = codeColors.lineNumber,
                            )
                        }
                    }

                    Spacer(Modifier.height(4.dp))
                    // 代码折叠按钮
                    if (codeLines.size > foldLimit) {
                        Box(
                            modifier = Modifier
                                .semantics { role = Role.Button }
                                .onClick {
                                    onToggleExpanded()
                                }
                                .fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .padding(vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (isExpanded) HugeIcons.ArrowUp01 else HugeIcons.ArrowDown01,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                                    modifier = Modifier.size(textStyle.fontSize.toDp())
                                )
                                Text(
                                    text = if (isExpanded) {
                                        stringResource(id = R.string.code_block_collapse)
                                    } else {
                                        androidx.compose.ui.res.pluralStringResource(
                                            R.plurals.code_block_show_more_lines,
                                            codeLines.size - foldLimit,
                                            codeLines.size - foldLimit,
                                        )
                                    },
                                    fontSize = textStyle.fontSize,
                                    lineHeight = textStyle.lineHeight,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CodeBlockWithLineNumbersWrapped(
    displayLines: List<String>,
    language: String,
    textStyle: TextStyle,
    colorPalette: HighlightTextColorPalette,
    lineNumberColor: androidx.compose.ui.graphics.Color,
) {
    val lineNumberWidth = remember(displayLines.size) {
        displayLines.size.toString().length
    }
    SelectionContainer {
        Column {
            displayLines.forEachIndexed { index, line ->
                Row(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = (index + 1).toString().padStart(lineNumberWidth, ' '),
                        fontSize = textStyle.fontSize,
                        lineHeight = textStyle.lineHeight,
                        fontFamily = JetbrainsMono,
                        color = lineNumberColor,
                        softWrap = false,
                        modifier = Modifier.padding(end = 8.dp)
                    )
                    CodeHighlightText(
                        code = line,
                        language = language,
                        fontSize = textStyle.fontSize,
                        lineHeight = textStyle.lineHeight,
                        colors = colorPalette,
                        overflow = TextOverflow.Visible,
                        softWrap = true,
                        fontFamily = JetbrainsMono,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun CodeBlockDefault(
    displayCode: String,
    displayLines: List<String>,
    language: String,
    textStyle: TextStyle,
    colorPalette: HighlightTextColorPalette,
    lineNumberColor: androidx.compose.ui.graphics.Color,
    autoWrap: Boolean,
    showLineNumbers: Boolean,
    scrollState: ScrollState,
) {
    Row(
        modifier = Modifier.then(
            if (autoWrap) {
                Modifier
            } else {
                Modifier.horizontalScroll(scrollState)
            }
        )
    ) {
        // 行号列
        if (showLineNumbers) {
            val lineNumberWidth = remember(displayLines.size) {
                displayLines.size.toString().length
            }
            Column(
                modifier = Modifier.padding(end = 8.dp)
            ) {
                displayLines.forEachIndexed { index, _ ->
                    Text(
                        text = (index + 1).toString().padStart(lineNumberWidth, ' '),
                        fontSize = textStyle.fontSize,
                        lineHeight = textStyle.lineHeight,
                        fontFamily = JetbrainsMono,
                        color = lineNumberColor,
                        softWrap = false,
                    )
                }
            }
        }

        // 代码列 (its height is animated by the block around it, not per line here)
        SelectionContainer {
            CodeHighlightText(
                code = displayCode,
                language = language,
                fontSize = textStyle.fontSize,
                lineHeight = textStyle.lineHeight,
                colors = colorPalette,
                overflow = TextOverflow.Visible,
                softWrap = autoWrap,
                fontFamily = JetbrainsMono
            )
        }
    }
}

@Composable
private fun HighlightCodeActions(
    language: String,
    scope: CoroutineScope,
    clipboardManager: Clipboard,
    code: String,
    createDocumentLauncher: ManagedActivityResultLauncher<String, Uri?>,
    navController: Navigator,
    completeCodeBlock: Boolean = true,
    previewMode: Boolean = false,
    canInlinePreview: Boolean = false,
    headerTextColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
    onTogglePreviewMode: () -> Unit = {},
    artifactSaved: Boolean = false,
    onSaveArtifact: () -> Unit = {},
    /** Opens the block full screen; null while it is still being written. */
    onOpenViewer: (() -> Unit)? = null,
    /** U3 - the header's words when they say more than the language ("HTML · Building… 120 lines"). */
    label: String? = null,
) {
    val context = LocalContext.current
    val normalizedLanguage = language.lowercase()
    val iconTint = headerTextColor.copy(alpha = 0.8f)
    // The header is a label, not a toolbar: the language, one worded Copy that ticks to Copied,
    // and everything else (full screen, preview, gallery, save) behind one overflow. Each target
    // is 48dp (they were 24dp icons in a row of five).
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label ?: language,
            style = MaterialTheme.typography.labelMedium,
            fontFamily = JetbrainsMono,
            color = headerTextColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )

        // The copy button says Copy and turns into Copied for a moment, with a confirm tick of haptics.
        var copied by me.rerere.rikkahub.ui.hooks.rememberCopiedFlag()
        val haptics = me.rerere.rikkahub.ui.components.ui.rememberAppHaptics()
        Row(
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .clip(MaterialTheme.shapes.small)
                .clickable(
                    onClickLabel = stringResource(R.string.code_block_copy),
                    role = Role.Button,
                ) {
                    haptics.confirm()
                    copied = true
                    scope.launch {
                        clipboardManager.setClipEntry(ClipEntry(ClipData.newPlainText("code", code)))
                    }
                }
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (copied) HugeIcons.Tick02 else HugeIcons.Copy01,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = stringResource(if (copied) R.string.copied else R.string.copy),
                style = MaterialTheme.typography.labelMedium,
                color = headerTextColor,
                maxLines = 1,
            )
        }

        var menuOpen by remember { mutableStateOf(false) }
        Box {
            Box(
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { menuOpen = true }
                    .padding(6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = HugeIcons.MoreHorizontal,
                    contentDescription = stringResource(R.string.more_options),
                    tint = iconTint,
                    modifier = Modifier.size(18.dp),
                )
            }
            AppDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                if (onOpenViewer != null) {
                    AppMenuItem(
                        text = { Text(stringResource(R.string.code_viewer_open)) },
                        onClick = {
                            menuOpen = false
                            onOpenViewer()
                        },
                        leadingIcon = { Icon(HugeIcons.ArrowExpand01, contentDescription = null) },
                    )
                }
                if (completeCodeBlock && normalizedLanguage in PREVIEWABLE_LANGUAGES) {
                    AppMenuItem(
                        text = { Text(stringResource(R.string.code_block_preview)) },
                        onClick = {
                            menuOpen = false
                            // Perf - html build + hashing + file IO stay off the main thread.
                            scope.launch {
                                val content = me.rerere.rikkahub.ui.pages.webview.codePreviewDocument(code = code, language = normalizedLanguage)
                                val contentId = withContext(Dispatchers.IO) {
                                    WebViewContentCache.store(context.cacheDir, content)
                                }
                                navController.navigate(
                                    Screen.WebView(
                                        contentId = contentId,
                                        storageHost = webViewOriginHost(contentId),
                                    )
                                )
                            }
                        },
                        leadingIcon = { Icon(HugeIcons.Eye, contentDescription = null) },
                    )
                }
                if (canInlinePreview) {
                    // Back to the page or picture card this block is showing the code of.
                    AppMenuItem(
                        text = {
                            Text(stringResource(if (previewMode) R.string.accessibility_code_view else R.string.code_block_show_card))
                        },
                        onClick = {
                            menuOpen = false
                            onTogglePreviewMode()
                        },
                        leadingIcon = {
                            Icon(if (previewMode) HugeIcons.Code else HugeIcons.View, contentDescription = null)
                        },
                    )
                    AppMenuItem(
                        text = {
                            Text(stringResource(if (artifactSaved) R.string.artifact_saved else R.string.artifact_save))
                        },
                        onClick = {
                            menuOpen = false
                            if (!artifactSaved) onSaveArtifact()
                        },
                        enabled = !artifactSaved,
                        leadingIcon = {
                            Icon(
                                imageVector = if (artifactSaved) HugeIcons.BookmarkCheck01 else HugeIcons.BookmarkAdd01,
                                contentDescription = null,
                                tint = if (artifactSaved) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                            )
                        },
                    )
                }
                AppMenuItem(
                    text = { Text(stringResource(R.string.code_block_save_file)) },
                    onClick = {
                        menuOpen = false
                        createDocumentLauncher.launch(codeFileName(language))
                    },
                    leadingIcon = { Icon(HugeIcons.Download04, contentDescription = null) },
                )
            }
        }
    }
}

@Composable
private fun CodeBlockPreview(
    code: String,
    language: String,
    modifier: Modifier = Modifier,
    /** U3 - called with the web view once its page has loaded and settled (the gallery's picture). */
    onLoaded: ((android.webkit.WebView) -> Unit)? = null,
) {
    val state = rememberWebViewState(
        data = me.rerere.rikkahub.ui.pages.webview.codePreviewDocument(code = code, language = language),
        baseUrl = me.rerere.rikkahub.ui.pages.webview.codePreviewBaseUrl(code),
        mimeType = "text/html",
        settings = {
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
        }
    )

    var view by remember { mutableStateOf<android.webkit.WebView?>(null) }
    WebView(
        state = state,
        modifier = modifier.clip(MaterialTheme.shapes.extraSmall),
        onCreated = { view = it },
        // The model wrote this page: it renders without a tap, so it may not leave the app.
        appOnly = true,
    )
    if (onLoaded != null) {
        LaunchedEffect(state.isLoading, view) {
            val loaded = view ?: return@LaunchedEffect
            if (state.isLoading) return@LaunchedEffect
            kotlinx.coroutines.delay(me.rerere.rikkahub.ui.pages.artifact.ArtifactThumbs.SETTLE_MS)
            onLoaded(loaded)
        }
    }
}

/**
 * U3 - a finished HTML page or SVG picture as a card: its title, kind, size and saved version, a
 * live thumbnail (a tap opens it full screen), and Open / Save / Show code.
 */
@Composable
internal fun ArtifactBlockCard(
    code: String,
    language: String,
    version: Int?,
    saved: Boolean,
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onShowCode: () -> Unit,
    modifier: Modifier = Modifier,
    onThumbnailReady: ((android.webkit.WebView) -> Unit)? = null,
    thumbnail: @Composable (Modifier) -> Unit = { m ->
        CodeBlockPreview(code = code, language = language, modifier = m, onLoaded = onThumbnailReady)
    },
) {
    val derived = remember(code, language) { me.rerere.rikkahub.data.repository.deriveArtifactTitle(language, code) }
    val title = derived.ifBlank {
        stringResource(if (language == "svg") R.string.artifact_kind_svg else R.string.artifact_kind_html)
    }
    val lines = remember(code) { code.lines().size }
    val linesLabel = pluralStringResource(R.plurals.artifact_lines, lines, lines)
    val meta = language.uppercase() + " · " + linesLabel + if (version != null && version > 1) " · v$version" else ""
    val openLabel = stringResource(R.string.artifact_open)
    AppCard(modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(
                imageVector = HugeIcons.WebDesign01,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(ARTIFACT_THUMB_HEIGHT)
                .clip(MaterialTheme.shapes.medium)
                .border(1.dp, MaterialTheme.appSurfaces.hairline, MaterialTheme.shapes.medium),
        ) {
            thumbnail(Modifier.fillMaxSize())
            // The page is a thumbnail here: a tap anywhere on it opens it full screen.
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable(onClickLabel = openLabel, role = Role.Button, onClick = onOpen),
            )
        }
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AppPrimaryButton(onClick = onOpen) { Text(openLabel) }
            AppSecondaryButton(onClick = onSave, enabled = !saved) {
                Text(stringResource(if (saved) R.string.artifact_saved else R.string.artifact_save))
            }
            AppQuietButton(onClick = onShowCode) { Text(stringResource(R.string.artifact_show_code)) }
        }
    }
}

private val ARTIFACT_THUMB_HEIGHT = 180.dp

class HighlightCodeVisualTransformation(
    val language: String,
    val highlighter: CodeHighlighter,
    val darkMode: Boolean,
    /**
     * improvement I5.2 - above this length the transformation returns plain text. A live
     * editor pays the highlight cost on every layout pass, so pathological files stay
     * uncolored instead of janky; 200k mirrors the highlighter's own Skip cap.
     */
    val maxHighlightLength: Int = 200_000,
) : VisualTransformation {
    // A text field calls filter() for the same text on repeated layouts; the one-entry
    // memo keeps per-keystroke cost to a single highlight pass in the editor.
    private var lastText: String? = null
    private var lastResult: AnnotatedString? = null

    override fun filter(text: AnnotatedString): TransformedText {
        if (text.text.length > maxHighlightLength) {
            return TransformedText(text = AnnotatedString(text.text), offsetMapping = OffsetMapping.Identity)
        }
        val memoized = lastResult
        if (text.text == lastText && memoized != null) {
            return TransformedText(text = memoized, offsetMapping = OffsetMapping.Identity)
        }
        val annotatedString = try {
            val colorPalette = if (darkMode) AtomOneDarkPalette else AtomOneLightPalette
            if (text.text.isEmpty()) {
                AnnotatedString("")
            } else {
                val tokens = highlighter.highlight(text.text, language)
                buildAnnotatedString {
                    tokens.forEach { token ->
                        buildHighlightText(token, colorPalette)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "HighlightCodeVisualTransformation: failed to highlight code", e)
            AnnotatedString(text.text)
        }
        lastText = text.text
        lastResult = annotatedString
        return TransformedText(
            text = annotatedString,
            offsetMapping = OffsetMapping.Identity
        )
    }
}

/** Lines a code block shows before folding: 10 with auto-collapse on, 40 without. */
internal fun codeFoldLimit(autoCollapse: Boolean): Int = if (autoCollapse) 10 else 40

/** A file name for saving a block: the time it was saved and the language's extension. */
internal fun codeFileName(language: String): String {
    val extension = when (language.lowercase()) {
        "kotlin" -> "kt"
        "java" -> "java"
        "python" -> "py"
        "javascript" -> "js"
        "typescript" -> "ts"
        "cpp", "c++" -> "cpp"
        "c" -> "c"
        "html" -> "html"
        "css" -> "css"
        "xml" -> "xml"
        "json" -> "json"
        "yaml", "yml" -> "yml"
        "markdown", "md" -> "md"
        "sql" -> "sql"
        "sh", "bash" -> "sh"
        "svg" -> "svg"
        else -> "txt"
    }
    return "code_${Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault())}.$extension"
}
