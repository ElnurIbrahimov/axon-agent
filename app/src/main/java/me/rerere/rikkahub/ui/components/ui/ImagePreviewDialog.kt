package me.rerere.rikkahub.ui.components.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import coil3.compose.rememberAsyncImagePainter
import com.dokar.sonner.ToastType
import com.jvziyaoyao.scale.image.pager.ImagePager
import com.jvziyaoyao.scale.zoomable.pager.rememberZoomablePagerState
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Share01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.context.LocalToaster
import org.koin.compose.koinInject

@Composable
fun ImagePreviewDialog(
    images: List<String>,
    initialPage: Int = 0,
    /** Set where an image can be edited with a prompt: edits the image on screen (the viewer closes). */
    onEdit: ((String) -> Unit)? = null,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val savingText = androidx.compose.ui.res.stringResource(R.string.image_preview_saving)
    val savedText = androidx.compose.ui.res.stringResource(R.string.image_preview_saved)
    val saveFailedText = androidx.compose.ui.res.stringResource(R.string.image_preview_save_failed)
    val filesManager: FilesManager = koinInject()
    val state = rememberZoomablePagerState(initialPage = initialPage) { images.size }
    val toaster = LocalToaster.current
    val lifecycleOwner = LocalLifecycleOwner.current
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Box {
            ImagePager(
                modifier = Modifier.fillMaxSize(),
                pagerState = state,
                imageLoader = { index ->
                    val painter = rememberAsyncImagePainter(images[index])
                    return@ImagePager Pair(painter, painter.intrinsicSize)
                },
            )

            // A visible way out: the viewer used to close only with the system Back gesture.
            IconButton(
                onClick = onDismissRequest,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .zIndex(1f)
                    .padding(8.dp),
            ) {
                Icon(HugeIcons.Cancel01, androidx.compose.ui.res.stringResource(R.string.image_preview_close), tint = Color.White)
            }
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(1f)
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (onEdit != null) {
                    IconButton(
                        onClick = {
                            val url = images[state.currentPage]
                            onDismissRequest()
                            onEdit(url)
                        },
                    ) {
                        Icon(HugeIcons.PencilEdit01, androidx.compose.ui.res.stringResource(R.string.image_edit_action), tint = Color.White)
                    }
                }
                IconButton(onClick = { shareImage(context, images[state.currentPage]) }) {
                    Icon(HugeIcons.Share01, androidx.compose.ui.res.stringResource(R.string.share), tint = Color.White)
                }
                IconButton(
                    onClick = {
                        lifecycleOwner.lifecycleScope.launch {
                            runCatching {
                                toaster.show(savingText)
                                val imgUrl = images[state.currentPage]
                                filesManager.saveMessageImage(context, imgUrl)
                                toaster.show(
                                    message = savedText,
                                    type = ToastType.Success,
                                )
                            }.onFailure {
                                it.printStackTrace()
                                // L14-07 - no raw exception text in the UI; localizable
                                // string here, details stay in the log.
                                toaster.show(
                                    message = saveFailedText,
                                    type = ToastType.Error
                                )
                            }
                        }
                    }
                ) {
                    Icon(HugeIcons.Download01, androidx.compose.ui.res.stringResource(R.string.save), tint = Color.White)
                }
            }
        }
    }
}

/** Shares an image: a local file as the image itself, a web image as its link. */
private fun shareImage(context: android.content.Context, url: String) {
    runCatching {
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND)
        val path = if (url.startsWith("file:")) url.toUri().path else null
        if (path != null) {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                java.io.File(path),
            )
            intent.type = "image/*"
            intent.putExtra(android.content.Intent.EXTRA_STREAM, uri)
            intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            intent.type = "text/plain"
            intent.putExtra(android.content.Intent.EXTRA_TEXT, url)
        }
        context.startActivity(
            android.content.Intent.createChooser(intent, null).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.onFailure { android.util.Log.w("ImagePreviewDialog", "share failed", it) }
}
