package me.rerere.rikkahub.ui.components.ai

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.dokar.sonner.ToastType
import com.yalantis.ucrop.UCrop
import com.yalantis.ucrop.UCropActivity
import kotlinx.coroutines.launch
import me.rerere.common.android.Logging
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.ui.context.LocalToaster
import java.io.File

/**
 * The path of a file another app writes for this one (the camera's shot, the crop's output),
 * saved with the screen: Android may kill this app while that app is in front, and the result
 * then comes back to a new process that must still know where the file is.
 */
@Composable
internal fun rememberPendingFile(): MutableState<String?> = rememberSaveable { mutableStateOf(null) }

/**
 * Hands a crop's [output] to [use] and only then runs [release] (which deletes the output and the
 * files it was made from), also when [use] fails or is cancelled. Releasing as soon as the result
 * arrived deleted the photo before the copy into the chat, which runs after a dispatch, read it.
 */
internal suspend fun <T : Any> handOverThenRelease(output: T?, use: suspend (T) -> Unit, release: () -> Unit) {
    try {
        if (output != null) use(output)
    } finally {
        release()
    }
}

@Composable
internal fun useCropLauncher(
    /** Takes the cropped image; the output is deleted once it returns. */
    onCroppedImageReady: suspend (Uri) -> Unit,
    onCleanup: (() -> Unit)? = null,
    aspectRatio: Pair<Float, Float>? = null,
    freeStyleCropEnabled: Boolean = true
): Pair<ActivityResultLauncher<Intent>, (Uri) -> Unit> {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    var cropOutputPath by rememberPendingFile()
    val scope = rememberCoroutineScope()
    val latestReady by rememberUpdatedState(onCroppedImageReady)
    val latestCleanup by rememberUpdatedState(onCleanup)

    val cropActivityLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val output = cropOutputPath?.let(::File)
        cropOutputPath = null
        if (result.resultCode == UCrop.RESULT_ERROR) {
            val error = result.data?.let { UCrop.getError(it) }
            Logging.log(
                "CropLauncher",
                "crop failed: ${error?.message} | ${error?.stackTraceToString()}"
            )
            toaster.show(
                "Failed to crop image: ${error?.message ?: "unknown error"}",
                type = ToastType.Error
            )
        }
        val cropped = output?.takeIf { result.resultCode == android.app.Activity.RESULT_OK }
        scope.launch {
            handOverThenRelease(cropped, use = { latestReady(Uri.fromFile(it)) }) {
                output?.delete()
                latestCleanup?.invoke()
            }
        }
    }

    val launchCrop: (Uri) -> Unit = { sourceUri ->
        val outputFile = File(context.appTempFolder, "crop_output_${System.currentTimeMillis()}.jpg")
        cropOutputPath = outputFile.path

        var crop = UCrop.of(sourceUri, Uri.fromFile(outputFile)).withOptions(UCrop.Options().apply {
            setFreeStyleCropEnabled(freeStyleCropEnabled)
            setAllowedGestures(
                UCropActivity.SCALE, UCropActivity.ROTATE, UCropActivity.NONE
            )
            setCompressionFormat(Bitmap.CompressFormat.PNG)
        }).withMaxResultSize(4096, 4096)
        aspectRatio?.let { (x, y) ->
            crop = crop.withAspectRatio(x, y)
        }
        val cropIntent = crop.getIntent(context)

        cropActivityLauncher.launch(cropIntent)
    }

    return Pair(cropActivityLauncher, launchCrop)
}
