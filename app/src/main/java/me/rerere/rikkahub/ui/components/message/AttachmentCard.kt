package me.rerere.rikkahub.ui.components.message

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.File02
import me.rerere.hugeicons.stroke.PlayCircle
import me.rerere.hugeicons.stroke.Video01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.openUrl

private const val TAG = "AttachmentCard"

/**
 * U8d - opens an attachment in the app the owner picks; a link the file provider cannot share
 * (imported or foreign data) opens as a link instead of crashing.
 */
internal fun openAttachment(context: Context, url: String) {
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        intent.data = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", url.toUri().toFile())
        context.startActivity(Intent.createChooser(intent, null))
    }.onFailure { first ->
        Log.d(TAG, "not a shareable file, opening as a link: ${first.message}")
        runCatching { context.openUrl(url) }.onFailure { Log.w(TAG, "attachment cannot be opened", it) }
    }
}

/** "PDF · 1.2 MB": the kind from the type or name, and the size when it is known. */
internal fun attachmentMeta(mime: String, fileName: String, bytes: Long?): String {
    val kind = when {
        mime == "application/pdf" -> "PDF"
        mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "DOCX"
        fileName.contains('.') -> fileName.substringAfterLast('.').uppercase().take(6)
        else -> mime.substringAfter('/').uppercase().take(6)
    }
    val size = bytes?.takeIf { it > 0 }?.let(::sizeLabel)
    return listOfNotNull(kind.takeIf { it.isNotBlank() && it != "*" }, size).joinToString(" · ")
}

/** "0:42", "12:05", "1:02:03". */
internal fun durationLabel(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

private fun sizeLabel(bytes: Long): String = when {
    bytes >= 1_048_576 -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

/** One shape for every attachment in a message: a picture or icon, its name, what it is. */
@Composable
internal fun AttachmentCard(
    title: String,
    meta: String?,
    onClick: () -> Unit,
    leading: @Composable () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.appSurfaces.raised,
        modifier = Modifier.widthIn(max = 280.dp),
    ) {
        Row(
            modifier = Modifier.padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center,
            ) { leading() }
            Column(modifier = Modifier.weight(1f, fill = false)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                meta?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** A video: its first frame with a play mark, its name and length. */
@Composable
internal fun VideoAttachment(url: String) {
    val context = LocalContext.current
    val info = produceState<Pair<Bitmap?, Long?>>(null to null, url) {
        value = withContext(Dispatchers.IO) { videoFrameAndLength(url) }
    }.value
    val name = url.toUri().lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.attachment_video)
    AttachmentCard(
        title = name,
        meta = info.second?.let(::durationLabel),
        onClick = { openAttachment(context, url) },
    ) {
        val frame = info.first
        if (frame != null) {
            Image(
                bitmap = frame.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Icon(
                imageVector = HugeIcons.PlayCircle,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.35f)),
            )
        } else {
            Icon(HugeIcons.Video01, contentDescription = null)
        }
    }
}

/** A document: its kind's icon, its name, its kind and size. */
@Composable
internal fun DocumentAttachment(url: String, fileName: String, mime: String) {
    val context = LocalContext.current
    val bytes = produceState<Long?>(null, url) {
        value = withContext(Dispatchers.IO) {
            runCatching { url.toUri().toFile().length() }
                .onFailure { Log.d(TAG, "no size for a non-file attachment: ${it.message}") }
                .getOrNull()
        }
    }.value
    AttachmentCard(
        title = fileName,
        meta = attachmentMeta(mime, fileName, bytes),
        onClick = { openAttachment(context, url) },
    ) {
        when (mime) {
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document" ->
                Icon(painter = painterResource(R.drawable.docx), contentDescription = null, modifier = Modifier.size(24.dp))
            "application/pdf" ->
                Icon(painter = painterResource(R.drawable.pdf), contentDescription = null, modifier = Modifier.size(24.dp))
            else -> Icon(imageVector = HugeIcons.File02, contentDescription = null, modifier = Modifier.size(24.dp))
        }
    }
}

/** A small first frame and the length of a local video; nulls when it cannot be read. */
private fun videoFrameAndLength(url: String): Pair<Bitmap?, Long?> {
    val retriever = MediaMetadataRetriever()
    return try {
        retriever.setDataSource(url.toUri().toFile().path)
        val length = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        val frame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, FRAME_PX, FRAME_PX)
        } else {
            retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }
        frame to length
    } catch (e: Exception) {
        Log.d(TAG, "no frame for $url: ${e.message}")
        null to null
    } finally {
        runCatching { retriever.release() }.onFailure { Log.d(TAG, "retriever release failed", it) }
    }
}

private const val FRAME_PX = 192
