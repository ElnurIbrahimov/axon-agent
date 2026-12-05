package me.rerere.rikkahub.ui.components.ai

import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import me.rerere.rikkahub.ui.theme.appSurfaces
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.runtime.key
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEach
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import coil3.compose.AsyncImage
import com.dokar.sonner.ToastType
import kotlinx.coroutines.launch
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Files02
import me.rerere.hugeicons.stroke.MusicNote03
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.ChatInputState
import org.koin.compose.koinInject
import androidx.compose.ui.res.stringResource
import me.rerere.rikkahub.R

@Composable
internal fun MediaFileInputRow(
    state: ChatInputState,
) {
    val filesManager: FilesManager = koinInject()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val managedFiles by androidx.compose.runtime.remember(filesManager) { filesManager.observe() }.collectAsState(initial = emptyList())
    val displayNameByRelativePath = remember(managedFiles) {
        managedFiles.associate { it.relativePath to it.displayName }
    }
    val displayNameByFileName = remember(managedFiles) {
        managedFiles.associate { it.relativePath.substringAfterLast('/') to it.displayName }
    }

    var previewImageIndex by remember { mutableStateOf<Int?>(null) }
    val imageUrls = remember(state.messageContent) {
        state.messageContent.filterIsInstance<UIMessagePart.Image>().map { it.url }
    }

    val appScope: me.rerere.rikkahub.AppScope = koinInject()
    val pendingDeletes = remember(appScope) {
        PendingAttachmentDeletes(appScope) { doomed -> filesManager.deleteChatFiles(listOf(doomed.toUri())) }
    }

    // The file goes only after the Undo window: one mis-tap on the small x used to lose it.
    fun removePart(part: UIMessagePart, url: String) {
        val at = state.messageContent.indexOf(part)
        state.messageContent = state.messageContent.filterNot { it == part }
        val deletes = state.shouldDeleteFileOnRemove(part)
        if (deletes) pendingDeletes.schedule(url)
        val res = context.applicationContext.resources
        toaster.show(
            message = res.getString(R.string.attachment_removed),
            action = com.dokar.sonner.TextToastAction(
                text = res.getString(R.string.chat_delete_undo_action),
                onClick = { toast ->
                    if (deletes) pendingDeletes.undo(url)
                    state.messageContent = state.messageContent.toMutableList().also {
                        it.add(at.coerceIn(0, it.size), part)
                    }
                    toaster.dismiss(toast)
                },
            ),
        )
    }

    fun openWithSystemChooser(url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.data = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                url.toUri().toFile()
            )
            context.startActivity(Intent.createChooser(intent, null))
        }.onFailure {
            toaster.show(
                message = context.getString(R.string.attachment_open_failed),
                type = ToastType.Error,
            )
        }
    }

    val chipScroll = rememberScrollState()
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .horizontalEdgeFade(chipScroll, 16.dp)
            .horizontalScroll(chipScroll)
            .padding(horizontal = 6.dp, vertical = 6.dp)
    ) {
        state.messageContent.fastForEach { part ->
            key(part) {
            ArrivingChip {
            when (part) {
                is UIMessagePart.Image -> {
                    ImageAttachmentTile(
                        url = part.url,
                        name = attachmentNameFromUrl(
                            url = part.url,
                            fallback = "image",
                            displayNameByRelativePath = displayNameByRelativePath,
                            displayNameByFileName = displayNameByFileName
                        ),
                        onRemove = { removePart(part, part.url) },
                        onClick = { previewImageIndex = imageUrls.indexOf(part.url).coerceAtLeast(0) },
                    )
                }

                is UIMessagePart.Video -> {
                    AttachmentChip(
                        title = attachmentNameFromUrl(
                            url = part.url,
                            fallback = "video",
                            displayNameByRelativePath = displayNameByRelativePath,
                            displayNameByFileName = displayNameByFileName
                        ),
                        leading = { AttachmentLeadingIcon(icon = HugeIcons.Video01) },
                        onRemove = { removePart(part, part.url) },
                        onClick = { openWithSystemChooser(part.url) }
                    )
                }

                is UIMessagePart.Audio -> {
                    AttachmentChip(
                        title = attachmentNameFromUrl(
                            url = part.url,
                            fallback = "audio",
                            displayNameByRelativePath = displayNameByRelativePath,
                            displayNameByFileName = displayNameByFileName
                        ),
                        leading = { AttachmentLeadingIcon(icon = HugeIcons.MusicNote03) },
                        onRemove = { removePart(part, part.url) },
                        onClick = { openWithSystemChooser(part.url) }
                    )
                }

                is UIMessagePart.Document -> {
                    val name = attachmentNameFromUrl(
                        url = part.url,
                        fallback = part.fileName,
                        displayNameByRelativePath = displayNameByRelativePath,
                        displayNameByFileName = displayNameByFileName
                    )
                    // The file's size is read off the main thread.
                    val size by androidx.compose.runtime.produceState<Long?>(null, part.url) {
                        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            part.url.toUri().path?.let { java.io.File(it) }?.takeIf { it.isFile }?.length()
                        }
                    }
                    AttachmentChip(
                        title = name,
                        subtitle = documentMeta(part.fileName.ifBlank { name }, size).takeIf { it.isNotEmpty() },
                        leading = { AttachmentLeadingIcon(icon = HugeIcons.Files02) },
                        onRemove = { removePart(part, part.url) },
                        onClick = { openWithSystemChooser(part.url) }
                    )
                }

                else -> Unit
            }
            }
            }
        }
    }

    previewImageIndex?.let { index ->
        ImagePreviewDialog(
            images = imageUrls,
            initialPage = index,
            onDismissRequest = { previewImageIndex = null }
        )
    }
}

@Composable
private fun AttachmentChip(
    title: String,
    leading: @Composable () -> Unit,
    onRemove: () -> Unit,
    onClick: (() -> Unit)? = null,
    subtitle: String? = null,
) {
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .height(44.dp)
                .padding(start = 8.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            leading()
            androidx.compose.foundation.layout.Column(modifier = Modifier.widthIn(min = 40.dp, max = 180.dp)) {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        maxLines = 1,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Box(
                modifier = Modifier
                    // L14-02 - click region first (48dp envelope), 26dp visual inside it.
                    .clickable(onClick = onRemove)
                    .minimumInteractiveComponentSize()
                    .clip(CircleShape)
                    .size(26.dp),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = HugeIcons.Cancel01,
                    contentDescription = stringResource(R.string.accessibility_remove_attachment),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
    // Flat on the raised colour, like the other chips on the composer card.
    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.appSurfaces.raised,
            content = content
        )
    } else {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.appSurfaces.raised,
            content = content
        )
    }
}

@Composable
private fun AttachmentLeadingIcon(
    icon: ImageVector,
) {
    Surface(
        modifier = Modifier.size(34.dp),
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun attachmentNameFromUrl(
    url: String,
    fallback: String,
    displayNameByRelativePath: Map<String, String>,
    displayNameByFileName: Map<String, String>,
): String {
    val parsed = runCatching { url.toUri() }.onFailure { me.rerere.rikkahub.data.ai.tools.logReadbackFailure(it) }.getOrNull()
    val relativePath = parsed?.path?.substringAfter("/files/", missingDelimiterValue = "")?.takeIf { it.isNotBlank() }
    if (relativePath != null) {
        displayNameByRelativePath[relativePath]?.let { return it }
    }

    val storedFileName = parsed?.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    if (storedFileName != null) {
        displayNameByFileName[storedFileName]?.let { return it }
        return storedFileName
    }

    return fallback
}

/** Files of removed attachments, deleted only once their Undo window has passed. */
internal class PendingAttachmentDeletes(
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val delayMs: Long = 6_000L,
    private val delete: (String) -> Unit,
) {
    private val jobs = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.Job>()

    fun schedule(url: String) {
        jobs.remove(url)?.cancel()
        jobs[url] = scope.launch {
            kotlinx.coroutines.delay(delayMs)
            jobs.remove(url)
            delete(url)
        }
    }

    /** True when the file was still waiting and is now kept. */
    fun undo(url: String): Boolean = jobs.remove(url)?.let { it.cancel(); true } ?: false
}

/** A photo waiting to be sent: a 64dp tile of the picture itself, with a small remove button. */
@Composable
private fun ImageAttachmentTile(url: String, name: String, onRemove: () -> Unit, onClick: () -> Unit) {
    Box(modifier = Modifier.size(64.dp)) {
        AsyncImage(
            model = url,
            contentDescription = name,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.appSurfaces.raised)
                .clickable(onClick = onClick),
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(4.dp)
                .size(22.dp)
                .clip(CircleShape)
                .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.55f))
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = HugeIcons.Cancel01,
                contentDescription = stringResource(R.string.accessibility_remove_attachment),
                tint = androidx.compose.ui.graphics.Color.White,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

/** A new attachment settles in with a short fade and grow. */
@Composable
private fun ArrivingChip(content: @Composable () -> Unit) {
    val shown = remember { androidx.compose.animation.core.MutableTransitionState(false).apply { targetState = true } }
    androidx.compose.animation.AnimatedVisibility(
        visibleState = shown,
        enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(180)) +
            androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(180), initialScale = 0.85f),
    ) {
        content()
    }
}

/** Fades the row's ends where more chips are scrolled out of sight. */
private fun Modifier.horizontalEdgeFade(scroll: androidx.compose.foundation.ScrollState, width: androidx.compose.ui.unit.Dp): Modifier =
    this
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val fade = width.toPx().coerceAtMost(size.width / 2)
            if (scroll.value > 0) {
                drawRect(
                    brush = Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = fade),
                    size = Size(fade, size.height),
                    blendMode = BlendMode.DstIn,
                )
            }
            if (scroll.value < scroll.maxValue) {
                drawRect(
                    brush = Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - fade, endX = size.width),
                    topLeft = Offset(size.width - fade, 0f),
                    size = Size(fade, size.height),
                    blendMode = BlendMode.DstIn,
                )
            }
        }

/** "B", "KB" or "MB" with one decimal past a megabyte. */
internal fun formatFileSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${(bytes + 512) / 1024} KB"
    else -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0))
}

/** "PDF · 2.1 MB": the file's type from its extension and its size, whichever are known. */
internal fun documentMeta(fileName: String, bytes: Long?): String {
    val type = fileName.substringAfterLast('.', "").uppercase(java.util.Locale.ROOT)
        .takeIf { it.isNotEmpty() && it.length <= 5 && it.all(Char::isLetterOrDigit) }
    return listOfNotNull(type, bytes?.takeIf { it > 0 }?.let(::formatFileSize)).joinToString(" · ")
}
