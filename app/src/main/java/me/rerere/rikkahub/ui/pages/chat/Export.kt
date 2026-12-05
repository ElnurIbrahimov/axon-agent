package me.rerere.rikkahub.ui.pages.chat

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Book02
import me.rerere.hugeicons.stroke.Book04
import me.rerere.hugeicons.stroke.Earth
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Wrench01
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.navigation3.runtime.NavKey
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.context.Navigator
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.crossfade
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyUIMessage
import me.rerere.ai.util.encodeBase64
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.components.message.MessagePartBlock
import me.rerere.rikkahub.ui.components.message.ReplyShareCard
import me.rerere.rikkahub.ui.components.message.ReplyShareCardWidth
import me.rerere.rikkahub.ui.components.message.ThinkingStep
import me.rerere.rikkahub.ui.components.message.ChatMessageServerToolStep
import me.rerere.rikkahub.ui.components.message.groupMessageParts
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.BitmapComposer
import me.rerere.rikkahub.ui.components.ui.ChainOfThought
import me.rerere.rikkahub.ui.components.ui.ChainOfThoughtScope
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import com.dokar.sonner.rememberToasterState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.theme.AxonTheme
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.exportImageFile
import me.rerere.rikkahub.utils.getActivity
import me.rerere.rikkahub.utils.JsonInstantPretty
import me.rerere.rikkahub.utils.jsonPrimitiveOrNull
import me.rerere.rikkahub.utils.toLocalString
import java.io.FileOutputStream
import java.time.LocalDateTime
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.Switch

@Composable
fun ChatExportSheet(
    visible: Boolean,
    onDismissRequest: () -> Unit,
    conversation: Conversation,
    selectedMessages: List<UIMessage>
) {
    val context = LocalContext.current
    val exportFailedText = androidx.compose.ui.res.stringResource(R.string.export_image_failed)
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val documentRenderer: me.rerere.rikkahub.data.documents.DocumentRenderer = org.koin.compose.koinInject()
    val density = LocalDensity.current
    val settings = LocalSettings.current
    var imageExportOptions by remember { mutableStateOf(ImageExportOptions()) }

    if (visible) {
        AppBottomSheet(
            onDismissRequest = onDismissRequest,
            sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 32.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(text = stringResource(id = R.string.chat_page_export_format))

                val markdownSuccessMessage =
                    stringResource(id = R.string.chat_page_export_success, "Markdown")
                val exportFailedMessage = stringResource(id = R.string.chat_page_export_failed)
                // The sheet is card-coloured: raised tiles, not cards on a card.
                AppCard(
                    onClick = {
                        scope.launch {
                            exportToMarkdown(
                                context = context,
                                conversation = conversation,
                                messages = selectedMessages,
                                speakerNames = settings.assistants.associate { it.id to it.name },
                            ).onSuccess { toaster.show(markdownSuccessMessage, type = ToastType.Success) }
                                .onFailure { toaster.show(exportFailedMessage, type = ToastType.Error) }
                            onDismissRequest()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.appSurfaces.raised,
                    contentPadding = PaddingValues(0.dp),
                ) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = {
                            Text(stringResource(id = R.string.chat_page_export_markdown))
                        },
                        supportingContent = {
                            Text(stringResource(id = R.string.chat_page_export_markdown_desc))
                        },
                        leadingContent = {
                            Icon(HugeIcons.File02, contentDescription = null)
                        }
                    )
                }

                val htmlSuccessMessage =
                    stringResource(id = R.string.chat_page_export_success, "HTML")
                AppCard(
                    onClick = {
                        scope.launch {
                            exportToHtml(
                                context = context,
                                conversation = conversation,
                                messages = selectedMessages,
                                speakerNames = settings.assistants.associate { it.id to it.name },
                                renderer = documentRenderer,
                            ).onSuccess { toaster.show(htmlSuccessMessage, type = ToastType.Success) }
                                .onFailure { toaster.show(exportFailedMessage, type = ToastType.Error) }
                            onDismissRequest()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.appSurfaces.raised,
                    contentPadding = PaddingValues(0.dp),
                ) {
                    ListItem(
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        headlineContent = {
                            Text(stringResource(id = R.string.chat_page_export_html))
                        },
                        supportingContent = {
                            Text(stringResource(id = R.string.chat_page_export_html_desc))
                        },
                        leadingContent = {
                            Icon(HugeIcons.Earth, contentDescription = null)
                        }
                    )
                }

                val imageSuccessMessage =
                    stringResource(id = R.string.chat_page_export_success, "Image")
                AppCard(
                    modifier = Modifier.fillMaxWidth(),
                    color = MaterialTheme.appSurfaces.raised,
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Column {
                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = {
                                Text(stringResource(id = R.string.chat_page_export_image))
                            },
                            supportingContent = {
                                Text(stringResource(id = R.string.chat_page_export_image_desc))
                            },
                            leadingContent = {
                                Icon(HugeIcons.Image02, contentDescription = null)
                            }
                        )

                        HorizontalDivider()

                        ListItem(
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            headlineContent = { Text(stringResource(R.string.chat_page_export_image_expand_reasoning)) },
                            trailingContent = {
                                Switch(
                                    checked = imageExportOptions.expandReasoning,
                                    onCheckedChange = {
                                        imageExportOptions = imageExportOptions.copy(expandReasoning = it)
                                    }
                                )
                            }
                        )

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.End
                        ) {
                            AppPrimaryButton(
                                onClick = {
                                    scope.launch {
                                        runCatching {
                                            exportToImage(
                                                context = context,
                                                scope = scope,
                                                density = density,
                                                conversation = conversation,
                                                messages = selectedMessages,
                                                settings = settings,
                                                options = imageExportOptions
                                            )
                                        }.onSuccess {
                                            // Success toast + dismiss fire only
                                            // on an ACTUAL success; the old code showed the
                                            // success toast even when the export failed.
                                            toaster.show(
                                                imageSuccessMessage,
                                                type = ToastType.Success
                                            )
                                            onDismissRequest()
                                        }.onFailure {
                                            it.printStackTrace()
                                            toaster.show(
                                                message = exportFailedText,
                                                type = ToastType.Error
                                            )
                                        }
                                    }
                                }
                            ) {
                                // Its own label: it reused the diagram's "Export".
                                Text(stringResource(R.string.chat_page_export_image_action))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The chat as a Markdown file and shared; built and written off the main thread (images are encoded inline). */
private suspend fun exportToMarkdown(
    context: Context,
    conversation: Conversation,
    messages: List<UIMessage>,
    // audit/rooms P5 - who produced each assistant turn. Empty outside a room, which keeps a 1:1
    // export exactly as it was ("Assistant").
    speakerNames: Map<Uuid, String> = emptyMap(),
): Result<Unit> {
    val filename = "chat-export-${LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))}.md"
    val file = withContext(Dispatchers.IO) {
        val markdown = buildMarkdownExport(conversation.title, LocalDateTime.now().toLocalString(), messages, speakerNames) {
            it.encodeBase64().getOrNull()?.base64
        }
        writeExportFile(context.appTempFolder, filename, markdown.toByteArray())
    }
    return file.mapCatching { shareExport(context, it, "text/markdown") }
}

/** The Markdown text of an export; [imageData] gives an image's inline data, or null. */
internal fun buildMarkdownExport(
    title: String,
    exportedAt: String,
    messages: List<UIMessage>,
    speakerNames: Map<Uuid, String>,
    imageData: (UIMessagePart.Image) -> String?,
): String =
    buildString {
        append("# $title\n\n")
        append("*Exported on $exportedAt*\n\n")

        messages.forEach { message ->
            val role = exportSpeakerLabel(message, speakerNames)
            append("$role:\n\n")
            message.parts.map { it.chartAsTable() }.forEach { part ->
                when (part) {
                    is UIMessagePart.Text -> {
                        append(me.rerere.rikkahub.ui.components.message.cleanShareText(part.text, message.parts))
                        appendLine()
                    }

                    is UIMessagePart.Image -> {
                        append("![Image](${imageData(part)})")
                        appendLine()
                    }

                    is UIMessagePart.Reasoning -> {
                        // One quoted line per reasoning line; they used to run together on one line.
                        part.reasoning.lines()
                            .filter { it.isNotBlank() }
                            .forEach { appendLine("> $it") }
                        appendLine()
                    }

                    is UIMessagePart.Tool -> {
                        append("**Tool**: `${part.toolName}`")
                        appendLine()
                        if (part.toolCallId.isNotBlank()) {
                            append("- Call ID: `${part.toolCallId}`")
                            appendLine()
                        }

                        append("Input:")
                        appendLine()
                        append("```json")
                        appendLine()
                        append(JsonInstantPretty.encodeToString(part.inputAsJson()))
                        appendLine()
                        append("```")
                        appendLine()

                        if (part.output.isNotEmpty()) {
                            append("Output:")
                            appendLine()
                            part.output.forEach { outputPart ->
                                when (outputPart) {
                                    is UIMessagePart.Text -> {
                                        append("```text")
                                        appendLine()
                                        append(outputPart.text)
                                        appendLine()
                                        append("```")
                                        appendLine()
                                    }

                                    is UIMessagePart.Reasoning -> {
                                        outputPart.reasoning.lines()
                                            .filter { it.isNotBlank() }
                                            .forEach {
                                                append("> $it")
                                                appendLine()
                                            }
                                    }

                                    is UIMessagePart.Image -> {
                                        append("![Tool Image](${imageData(outputPart)})")
                                        appendLine()
                                    }

                                    is UIMessagePart.Document -> {
                                        // These URLs are DEVICE-LOCAL
                                        // (file:///data/user/0/... or content://): a share
                                        // recipient gets a dead link. Label only.
                                        append("(document attached: ${outputPart.fileName})")
                                        appendLine()
                                    }

                                    is UIMessagePart.Video -> {
                                        append("(video attached)")
                                        appendLine()
                                    }

                                    is UIMessagePart.Audio -> {
                                        append("(audio attached)")
                                        appendLine()
                                    }

                                    else -> {}
                                }
                            }
                        }
                        appendLine()
                    }

                    else -> {}
                }
            }
            appendLine()
            append("---")
            appendLine()
        }
    }

/**
 * Writes an export file. Export used to say "Exported" whatever happened: a write that failed only
 * printed a stack trace.
 */
internal fun writeExportFile(dir: java.io.File, name: String, bytes: ByteArray): Result<java.io.File> = runCatching {
    val file = dir.resolve(name)
    if (file.exists()) file.delete()
    FileOutputStream(file).use { it.write(bytes) }
    file
}.onFailure { android.util.Log.w("ChatExport", "export file not written", it) }

private fun shareExport(context: Context, file: java.io.File, mimeType: String) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    shareFile(context, uri, mimeType)
}

/**
 * SOTA 0.4 - single-file HTML export: a polished standalone page (messages,
 * collapsible reasoning, compact tool cards) that opens in any browser.
 */
private suspend fun exportToHtml(
    context: Context,
    conversation: Conversation,
    messages: List<UIMessage>,
    speakerNames: Map<Uuid, String> = emptyMap(),
    renderer: me.rerere.rikkahub.data.documents.DocumentRenderer,
): Result<Unit> {
    val filename = "chat-export-${
        LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
    }.html"

    // Formulas become MathML through the document engine (KaTeX); if it fails they stay TeX.
    val spans = messages.flatMap { m ->
        m.parts.filterIsInstance<UIMessagePart.Text>().flatMap { me.rerere.rikkahub.data.documents.extractMath(it.text).second }
    }.distinct()
    val mathMl: Map<me.rerere.rikkahub.data.documents.MathSpan, String?> = if (spans.isEmpty()) {
        emptyMap()
    } else {
        try {
            spans.zip(renderer.mathMl(spans)).toMap()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // The export never fails for its formulas: they stay readable as TeX.
            android.util.Log.w("ChatExport", "formulas stay as TeX", e)
            emptyMap()
        }
    }
    val file = withContext(Dispatchers.IO) {
        val html = buildHtmlExport(
            title = conversation.title,
            exportedAt = LocalDateTime.now().toLocalString(),
            messages = messages,
            speakerNames = speakerNames,
            math = { mathMl[it] },
        )
        writeExportFile(context.appTempFolder, filename, html.toByteArray())
    }
    return file.mapCatching { shareExport(context, it, "text/html") }
}

/**
 * Pure HTML renderer (JVM-tested in ChatHtmlExportTest): every dynamic value is
 * escaped, fenced code blocks become <pre>, reasoning and tool calls fold into
 * <details> cards, and the output is self-contained (inline CSS, no scripts).
 */
/**
 * audit/rooms P5 - the name that belongs above a turn in an export.
 *
 * A room export that says "Assistant" five times is a transcript of nobody: the reader cannot tell
 * which member claimed what. Falls back to "Assistant" for a 1:1 chat, an untagged legacy turn, or
 * a member the settings no longer know about.
 */
internal fun exportSpeakerLabel(message: UIMessage, speakerNames: Map<Uuid, String>): String {
    if (message.role == MessageRole.USER) return "**User**"
    val name = message.speakerId?.let { speakerNames[it] }?.takeIf { it.isNotBlank() }
    return "**${name ?: "Assistant"}**"
}

internal fun buildHtmlExport(
    title: String,
    exportedAt: String,
    messages: List<UIMessage>,
    /** audit/rooms P5 - speaker names by id; empty for a 1:1 export ("Assistant"). */
    speakerNames: Map<Uuid, String> = emptyMap(),
    /** A formula as MathML (the document engine's KaTeX); null keeps its TeX in a code span. */
    math: (me.rerere.rikkahub.data.documents.MathSpan) -> String? = { null },
): String {
    val sb = StringBuilder()
    sb.append("<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n")
    sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
    sb.append("<title>").append(escapeHtml(title)).append("</title>\n")
    // The print theme (light, A4, bordered tables), so the page reads and prints as a document.
    sb.append("<style>").append(me.rerere.rikkahub.data.documents.EXPORT_PRINT_CSS)
    sb.append(".meta{color:#57606a;font-size:12px;margin:0 0 20px}")
    sb.append(".msg{margin:16px 0;padding:12px 16px;border-radius:12px;background:#ffffff;border:1px solid #d0d7de;break-inside:auto}")
    sb.append(".msg.user{background:#f0f7f6;border-color:#9fd3cb}")
    sb.append(".role{font-size:11px;text-transform:uppercase;letter-spacing:.08em;color:#57606a;margin-bottom:6px}")
    sb.append("details{margin:8px 0}summary{cursor:pointer;color:#57606a;font-size:12px}")
    sb.append(".reasoning-body,.tool-output{color:#3d444d;font-size:12px;white-space:pre-wrap}")
    sb.append("p{margin:6px 0}")
    sb.append("</style>\n</head>\n<body>\n")
    sb.append("<h1>").append(escapeHtml(title)).append("</h1>\n")
    sb.append("<p class=\"meta\">Exported ").append(escapeHtml(exportedAt)).append("</p>\n")

    messages.forEach { message ->
        val isUser = message.role == MessageRole.USER
        sb.append("<div class=\"msg ").append(if (isUser) "user" else "assistant").append("\">\n")
        val label = if (isUser) "User" else message.speakerId?.let { speakerNames[it] }
            ?.takeIf { it.isNotBlank() } ?: "Assistant"
        sb.append("<div class=\"role\">").append(escapeHtml(label)).append("</div>\n")
        message.parts.map { it.chartAsTable() }.forEach { part ->
            when (part) {
                // The reply's Markdown is rendered (tables, emphasis, code, math); raw HTML stays text.
                is UIMessagePart.Text -> sb.append(
                    me.rerere.rikkahub.data.documents.exportMarkdownHtml(
                        me.rerere.rikkahub.ui.components.message.cleanShareText(part.text, message.parts),
                        math,
                    ),
                ).append('\n')
                is UIMessagePart.Reasoning -> {
                    sb.append("<details class=\"reasoning\"><summary>Reasoning</summary>")
                    sb.append("<div class=\"reasoning-body\">").append(escapeHtml(part.reasoning)).append("</div></details>\n")
                }
                is UIMessagePart.Tool -> {
                    sb.append("<details class=\"tool\"><summary>Tool: ").append(escapeHtml(part.toolName)).append("</summary>\n")
                    sb.append("<pre class=\"tool-input\">")
                        .append(escapeHtml(runCatching { JsonInstantPretty.encodeToString(part.inputAsJson()) }.getOrDefault(part.input)))
                        .append("</pre>\n")
                    part.output.forEach { out ->
                        if (out is UIMessagePart.Text) {
                            sb.append("<pre class=\"tool-output\">").append(escapeHtml(out.text.take(4000))).append("</pre>\n")
                        }
                    }
                    sb.append("</details>\n")
                }
                is UIMessagePart.Image -> sb.append("<p class=\"meta\">[image]</p>\n")
                is UIMessagePart.Document -> sb.append("<p class=\"meta\">[document: ").append(escapeHtml(part.fileName)).append("]</p>\n")
                is UIMessagePart.Video -> sb.append("<p class=\"meta\">[video]</p>\n")
                is UIMessagePart.Audio -> sb.append("<p class=\"meta\">[audio]</p>\n")
                else -> {}
            }
        }
        sb.append("</div>\n")
    }
    sb.append("</body>\n</html>\n")
    return sb.toString()
}

private fun escapeHtml(value: String): String = value
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
    // Single-quote too: no attribute-context sink today, but
    // the escaper must be complete before one appears.
    .replace("'", "&#39;")

private suspend fun exportToImage(
    context: Context,
    scope: CoroutineScope,
    density: Density,
    conversation: Conversation,
    messages: List<UIMessage>,
    settings: Settings,
    options: ImageExportOptions = ImageExportOptions()
) {
    val filename = "chat-export-${LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))}.png"
    val composer = BitmapComposer(scope)
    val activity = context.getActivity()
    if (activity == null) {
        withContext(Dispatchers.Main) {
            Toast.makeText(context, context.getString(R.string.export_image_failed), Toast.LENGTH_SHORT).show()
        }
        return
    }

    // A chat taller than one page is split into pages instead of being cut off.
    val capPx = exportPageCapPx(density)
    val pages = renderInPages(
        items = messages,
        render = { part ->
            composer.composableToBitmap(
                activity = activity,
                width = 540.dp,
                screenDensity = density,
                content = {
                    CompositionLocalProvider(LocalSettings provides settings) {
                        ExportedChatImage(
                            conversation = conversation,
                            messages = part,
                            options = options
                        )
                    }
                }
            )
        },
        fits = { it.height < capPx },
        discard = { it.recycle() },
    )

    try {
        val uris = pages.mapIndexed { index, bitmap ->
            val name = if (pages.size == 1) filename else filename.removeSuffix(".png") + "-${index + 1}.png"
            // Encoded once and off the main thread: a long chat's pages froze the phone for seconds.
            val file = withContext(Dispatchers.IO) {
                context.appTempFolder.resolve(name).also { file ->
                    if (file.exists()) file.delete()
                    file.createNewFile()
                    FileOutputStream(file).use { fos ->
                        bitmap.compress(Bitmap.CompressFormat.PNG, 90, fos)
                    }
                }
            }
            // The gallery gets a copy of that file, not a second encode. Best-effort: a failed
            // gallery save must not stop the share. Below Q it may ask for the storage permission,
            // so there it stays on the main thread.
            try {
                withContext(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Dispatchers.IO else Dispatchers.Main) {
                    context.exportImageFile(activity, file, name)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ChatExport", "saving $name to the gallery failed", e)
            }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }
        shareFiles(context, uris, "image/png")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e.printStackTrace()
        withContext(Dispatchers.Main) {
            Toast.makeText(context, context.getString(R.string.export_image_failed), Toast.LENGTH_SHORT).show()
        }
    } finally {
        pages.forEach { it.recycle() }
    }
}

/** The tallest page of an exported chat image: a 10,000 dp page is a 190 MB bitmap at density 3. */
internal const val EXPORT_PAGE_MAX_DP = 4_000f

internal fun exportPageCapPx(density: Density): Int = (density.density * EXPORT_PAGE_MAX_DP).roundToInt()

/**
 * Renders [items] as one page, or splits them into consecutive halves until every page [fits].
 * A single item that does not fit on its own is kept (cut off) rather than dropped.
 */
internal suspend fun <T, R> renderInPages(
    items: List<T>,
    render: suspend (List<T>) -> R,
    fits: (R) -> Boolean,
    discard: (R) -> Unit,
): List<R> {
    val page = render(items)
    if (fits(page) || items.size <= 1) return listOf(page)
    discard(page)
    val middle = items.size / 2
    return renderInPages(items.subList(0, middle), render, fits, discard) +
        renderInPages(items.subList(middle, items.size), render, fits, discard)
}

/**
 * One reply as a Clay image card ([ReplyShareCard]), saved as a PNG and handed to the share sheet:
 * [question] as a grey line over the answer, [modelName] in the footer with the orb.
 */
internal suspend fun shareReplyCard(
    context: Context,
    scope: CoroutineScope,
    density: Density,
    settings: Settings,
    reply: UIMessage,
    question: String?,
    modelName: String?,
): Result<Unit> {
    val answer = me.rerere.rikkahub.ui.components.message.shareCardAnswer(reply.parts)
    if (answer.isBlank()) return Result.failure(IllegalArgumentException("the reply has no text"))
    val activity = context.getActivity() ?: return Result.failure(IllegalStateException("no activity to draw in"))
    val date = java.time.LocalDate.now().format(
        java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM),
    )
    val bitmap = BitmapComposer(scope).composableToBitmap(
        activity = activity,
        width = ReplyShareCardWidth,
        screenDensity = density,
    ) {
        val navBackStack = remember { mutableStateListOf<NavKey>() }
        val toasterState = rememberToasterState()
        CompositionLocalProvider(LocalSettings provides settings) {
            AxonTheme {
                CompositionLocalProvider(
                    LocalNavController provides remember(navBackStack) { Navigator(navBackStack) },
                    LocalToaster provides toasterState,
                ) {
                    ReplyShareCard(
                        answer = answer,
                        question = question,
                        modelName = modelName,
                        date = date,
                        modifier = Modifier.width(ReplyShareCardWidth),
                    )
                }
            }
        }
    }
    return try {
        val name = "axon-reply-${LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))}.png"
        val file = withContext(Dispatchers.IO) {
            val out = context.appTempFolder.resolve(name)
            FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            out
        }
        shareFile(context, FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file), "image/png")
        Result.success(Unit)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w("ChatExport", "reply card not shared", e)
        Result.failure(e)
    } finally {
        bitmap.recycle()
    }
}

data class ImageExportOptions(val expandReasoning: Boolean = false)

@Composable
private fun ExportedChatImage(
    conversation: Conversation,
    messages: List<UIMessage>,
    options: ImageExportOptions = ImageExportOptions()
) {
    val navBackStack = remember { mutableStateListOf<NavKey>() }
    val navigator = Navigator(navBackStack)
    val toasterState = rememberToasterState()
    AxonTheme {
        CompositionLocalProvider(
            LocalNavController provides navigator,
            LocalToaster provides toasterState
        ) {
            Surface(
                modifier = Modifier.width(540.dp) // like 1080p but with density independence
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f, fill = false)) {
                            Text(
                                text = conversation.title,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold
                            )
                            Text(
                                text = "${LocalDateTime.now().toLocalString()}  ${stringResource(R.string.app_name)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        me.rerere.rikkahub.ui.pages.setting.AxonMark(
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(48.dp),
                        )
                    }

                    // Messages
                    messages.forEach { message ->
                        ExportedChatMessage(
                            message = message,
                            options = options,
                            prevMessage = messages.getOrNull(messages.indexOf(message) - 1)
                        )
                    }

                    // Watermark
                    Column {
                        Text(
                            text = stringResource(R.string.export_image_warning),
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                        )
                    }
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun ExportedChatMessage(
    message: UIMessage,
    prevMessage: UIMessage? = null,
    options: ImageExportOptions = ImageExportOptions()
) {
    if (message.parts.isEmptyUIMessage()) return
    val context = LocalContext.current
    val settings = LocalSettings.current
    val model = message.modelId?.let { settings.findModelById(it) }
    // Always show model icon for assistant messages in exported images
    val showModelIcon = message.role == MessageRole.ASSISTANT && prevMessage?.role == MessageRole.USER
    val iconLabel = when {
        model?.modelId?.isNotBlank() == true -> model.modelId
        model?.displayName?.isNotBlank() == true -> model.displayName
        else -> "AI"
    }
    // Key on the CONTENT of every part, not the count + last hash: a part edited in place
    // (or two edits that swapped contents) kept the old grouping otherwise.
    val partsKey = message.parts.joinToString("|") { it.hashCode().toString() }
    val groupedParts = remember(partsKey) { message.parts.groupMessageParts() }
    val messageContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .widthIn(max = (540 * 0.9).dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = if (message.role == MessageRole.USER) Alignment.End else Alignment.Start
        ) {
            groupedParts.forEach { block ->
                when (block) {
                    is MessagePartBlock.ThinkingBlock -> {
                        if (block.steps.isNotEmpty()) {
                            ChainOfThought(
                                steps = block.steps,
                                collapsedVisibleCount = block.steps.size
                            ) { step ->
                                when (step) {
                                    is ThinkingStep.ReasoningStep -> {
                                        ExportedReasoningStep(
                                            reasoning = step.reasoning,
                                            expanded = options.expandReasoning
                                        )
                                    }

                                    is ThinkingStep.ToolStep -> {
                                        ExportedToolStep(
                                            tool = step.tool
                                        )
                                    }

                                    is ThinkingStep.ServerToolStep -> {
                                        ChatMessageServerToolStep(tool = step.tool)
                                    }

                                    // Export groups without folding, so narration never
                                    // reaches it; the text renders as a content block.
                                    is ThinkingStep.NarrationStep -> Unit
                                }
                            }
                        }
                    }

                    is MessagePartBlock.ContentBlock -> {
                        when (val part = block.part) {
                            is UIMessagePart.Text -> {
                                if (part.text.isNotBlank()) {
                                    ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
                                        if (message.role == MessageRole.USER) {
                                            Card(
                                                shape = MaterialTheme.shapes.medium,
                                            ) {
                                                MarkdownBlock(
                                                    content = part.text,
                                                    modifier = Modifier.padding(8.dp)
                                                )
                                            }
                                        } else {
                                            if (settings.displaySetting.showAssistantBubble) {
                                                Card(
                                                    shape = MaterialTheme.shapes.medium,
                                                    colors = CardDefaults.cardColors(
                                                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                                    )
                                                ) {
                                                    MarkdownBlock(
                                                        content = part.text,
                                                        modifier = Modifier.padding(8.dp)
                                                    )
                                                }
                                            } else {
                                                MarkdownBlock(
                                                    content = part.text,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            is UIMessagePart.Image -> {
                                AsyncImage(
                                    model = ImageRequest.Builder(context)
                                        .data(part.url)
                                        .allowHardware(false)
                                        .crossfade(false)
                                        .build(),
                                    contentDescription = null,
                                    modifier = Modifier
                                        .sizeIn(maxHeight = 300.dp)
                                        .clip(RoundedCornerShape(12.dp)),
                                )
                            }

                            else -> {
                                // Other parts are not rendered in image export for now
                            }
                        }
                    }
                }
            }
        }
    }

    if (showModelIcon) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(top = 8.dp)
        ) {
            AutoAIIcon(
                name = iconLabel,
                modifier = Modifier
                    .padding(top = 8.dp)
                    .size(36.dp)
            )

            Text(
                text = iconLabel,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 8.dp)
            )
        }
    }
    messageContent()
}

@Composable
private fun ChainOfThoughtScope.ExportedReasoningStep(
    reasoning: UIMessagePart.Reasoning,
    expanded: Boolean
) {
    val duration = reasoning.finishedAt?.let { endTime ->
        endTime - reasoning.createdAt
    } ?: (kotlin.time.Clock.System.now() - reasoning.createdAt)

    ControlledChainOfThoughtStep(
        expanded = expanded,
        onExpandedChange = {},
        icon = {
            Icon(
                painter = painterResource(R.drawable.deepthink),
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.secondary
            )
        },
        label = {
            Text(
                text = stringResource(R.string.deep_thinking),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary
            )
        },
        extra = if (duration > 0.seconds) {
            {
                Text(
                    text = duration.toString(DurationUnit.SECONDS, 1),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary
                )
            }
        } else {
            null
        },
        contentVisible = expanded,
        content = {
            MarkdownBlock(
                content = reasoning.reasoning,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    )
}

@Composable
private fun ChainOfThoughtScope.ExportedToolStep(
    tool: UIMessagePart.Tool
) {
    val memoryAction = runCatching {
        tool.inputAsJson().jsonObject["action"]?.jsonPrimitiveOrNull?.contentOrNull
    }.getOrNull()
    val title = when (tool.toolName) {
        "memory_tool" -> when (memoryAction) {
            "create" -> stringResource(R.string.chat_message_tool_create_memory)
            "edit" -> stringResource(R.string.chat_message_tool_edit_memory)
            "delete" -> stringResource(R.string.chat_message_tool_delete_memory)
            else -> stringResource(R.string.chat_message_tool_call_generic, tool.toolName)
        }

        "search_web" -> {
            val query = runCatching {
                tool.inputAsJson().jsonObject["query"]?.jsonPrimitiveOrNull?.contentOrNull ?: ""
            }.getOrDefault("")
            stringResource(R.string.chat_message_tool_search_web, query)
        }

        "scrape_web" -> stringResource(R.string.chat_message_tool_scrape_web)
        else -> stringResource(R.string.chat_message_tool_call_generic, tool.toolName)
    }
    ControlledChainOfThoughtStep(
        expanded = true,
        onExpandedChange = {},
        icon = {
            Icon(
                imageVector = when (tool.toolName) {
                    "memory_tool" -> when (memoryAction) {
                        "create", "edit" -> HugeIcons.Book04
                        "delete" -> HugeIcons.Book02
                        else -> HugeIcons.Wrench01
                    }

                    "search_web" -> HugeIcons.Search01
                    "scrape_web" -> HugeIcons.Earth
                    else -> HugeIcons.Wrench01
                },
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.secondary
            )
        },
        label = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.secondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
        contentVisible = false,
        content = null,
    )
}

private fun shareFiles(context: Context, uris: List<Uri>, mimeType: String) {
    if (uris.size == 1) return shareFile(context, uris.first(), mimeType)
    val intent = android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
        type = mimeType
        putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, ArrayList(uris))
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(
        android.content.Intent.createChooser(
            intent,
            context.getString(R.string.chat_page_export_share_via)
        )
    )
}

private fun shareFile(context: Context, uri: Uri, mimeType: String) {
    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(android.content.Intent.EXTRA_STREAM, uri)
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(
        android.content.Intent.createChooser(
            intent,
            context.getString(R.string.chat_page_export_share_via)
        )
    )
}

/** A drawn chart exports as its numbers in a table. */
internal fun UIMessagePart.chartAsTable(): UIMessagePart {
    if (this !is UIMessagePart.Tool || toolName != me.rerere.rikkahub.data.ai.tools.local.RENDER_CHART_TOOL) return this
    val spec = (me.rerere.rikkahub.data.ai.tools.local.parseChart(input) as? me.rerere.rikkahub.data.ai.tools.local.ChartParse.Ok)?.spec
        ?: return this
    return UIMessagePart.Text(me.rerere.rikkahub.data.ai.tools.local.chartMarkdownTable(spec))
}
