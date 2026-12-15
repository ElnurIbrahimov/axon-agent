package me.rerere.rikkahub.ui.components.ai

import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.dokar.sonner.ToastType
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionCamera
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.ImageUtils
import me.rerere.rikkahub.utils.isAllowedFileType
import org.koin.compose.koinInject
import java.io.File
import kotlin.uuid.Uuid
import kotlinx.coroutines.launch

internal data class ChatAttachmentPickerActions(
    val onTakePicture: () -> Unit,
    val onPickImage: () -> Unit,
    val onPickVideo: () -> Unit,
    val onPickAudio: () -> Unit,
    val onPickFile: () -> Unit,
)

/**
 * Runs a picked file's copy on the IO dispatcher. The pickers copied on the main thread, so a large
 * video or photo froze the app, and a file that could not be read crashed it; it now fails softly.
 */
internal suspend fun <T> importPicked(copy: () -> T): Result<T> = try {
    Result.success(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { copy() })
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: Exception) {
    Log.w("ChatAttachmentPicker", "picked file could not be copied", e)
    Result.failure(e)
}

/**
 * [importPicked] for files copied into the chat: nothing copied is a failure too. The copy skips a
 * file it cannot read, and an empty result used to count as done: nothing attached, no message.
 */
internal suspend fun <T> importAttachments(copy: () -> List<T>): Result<List<T>> =
    importPicked(copy).mapCatching { copied ->
        copied.ifEmpty { throw java.io.IOException("no picked file could be copied") }
    }

/**
 * Attaches photos picked in the "+" sheet's recent strip: copied into the chat off the main thread
 * (no crop: a strip pick is the quick way), then [onAttached]. A copy that fails says so.
 */
@Composable
internal fun rememberAttachPhotos(inputState: ChatInputState, onAttached: () -> Unit): (List<Uri>) -> Unit {
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val filesManager: FilesManager = koinInject()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val latestOnAttached = androidx.compose.runtime.rememberUpdatedState(onAttached)
    return remember(inputState, filesManager, scope) {
        { uris: List<Uri> ->
            if (uris.isNotEmpty()) {
                scope.launch {
                    importAttachments { filesManager.createChatFilesByContents(uris) }
                        .onSuccess {
                            inputState.addImages(it)
                            latestOnAttached.value()
                        }
                        .onFailure { toaster.show(resources.getString(R.string.chat_input_file_read_failed, ""), type = ToastType.Error) }
                }
            }
        }
    }
}

@Composable
internal fun rememberChatAttachmentPickerActions(
    inputState: ChatInputState,
    setting: Settings,
    onAttachmentAdded: () -> Unit,
): ChatAttachmentPickerActions {
    val context = LocalContext.current
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val filesManager: FilesManager = koinInject()
    // Every copy into the chat runs off the main thread: a big video or photo used to freeze the app.
    val importScope = androidx.compose.runtime.rememberCoroutineScope()
    // Copies into the chat and returns once the copy is done, so what it was copied from can go after.
    suspend fun attachNow(uris: List<Uri>, add: (List<Uri>) -> Unit) {
        importAttachments { filesManager.createChatFilesByContents(uris) }
            .onSuccess {
                add(it)
                onAttachmentAdded()
            }
            .onFailure { toaster.show(resources.getString(R.string.chat_input_file_read_failed, ""), type = ToastType.Error) }
    }
    fun attach(uris: List<Uri>, add: (List<Uri>) -> Unit, after: () -> Unit = {}) {
        importScope.launch {
            try {
                attachNow(uris, add)
            } finally {
                after()
            }
        }
    }
    val cameraPermission = rememberPermissionState(PermissionCamera)
    PermissionManager(permissionState = cameraPermission)

    // The shot's file outlives a process death while the camera is in front (see rememberPendingFile).
    var cameraOutputPath by rememberPendingFile()
    fun cameraUriOf(path: String): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(path))
    val (_, launchCameraCrop) = useCropLauncher(
        onCroppedImageReady = { croppedUri -> attachNow(listOf(croppedUri), inputState::addImages) },
        onCleanup = {
            cameraOutputPath?.let { File(it).delete() }
            cameraOutputPath = null
        }
    )
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { captureSuccessful ->
        val shot = cameraOutputPath
        if (captureSuccessful && shot != null) {
            if (setting.displaySetting.skipCropImage) {
                cameraOutputPath = null
                attach(listOf(cameraUriOf(shot)), inputState::addImages) { File(shot).delete() }
            } else {
                launchCameraCrop(cameraUriOf(shot))
            }
        } else {
            shot?.let { File(it).delete() }
            cameraOutputPath = null
        }
    }
    val onTakePicture: () -> Unit = {
        if (cameraPermission.allRequiredPermissionsGranted) {
            val shot = context.cacheDir.resolve("camera_${Uuid.random()}.jpg")
            cameraOutputPath = shot.path
            cameraLauncher.launch(cameraUriOf(shot.path))
        } else {
            cameraPermission.requestPermissions()
        }
    }

    var preCropTempPath by rememberPendingFile()
    val (_, launchImageCrop) = useCropLauncher(
        onCroppedImageReady = { croppedUri -> attachNow(listOf(croppedUri), inputState::addImages) },
        onCleanup = {
            preCropTempPath?.let { File(it).delete() }
            preCropTempPath = null
        }
    )
    val imagePickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) {
                Log.d("ImagePickButton", "Selected URIs: $selectedUris")
                if (setting.displaySetting.skipCropImage) {
                    attach(selectedUris, inputState::addImages)
                } else if (selectedUris.size == 1) {
                    val tempFile = File(context.appTempFolder, "pick_temp_${System.currentTimeMillis()}.jpg")
                    val source = selectedUris.first()
                    importScope.launch {
                        importPicked {
                            // HEIF/HEIC（尤其 HDR HEIF）交给 UCrop 前先解码转为 JPEG，规避裁剪解码失败
                            val converted = ImageUtils.isHeifImage(context, source) &&
                                ImageUtils.convertHeifToJpeg(context, source, tempFile)
                            if (!converted) {
                                context.contentResolver.openInputStream(source)?.use { input ->
                                    tempFile.outputStream().use { output -> input.copyTo(output) }
                                }
                            }
                        }.onSuccess {
                            preCropTempPath = tempFile.path
                            launchImageCrop(tempFile.toUri())
                        }.onFailure {
                            Log.e("ImagePickButton", "Failed to copy image to temp, falling back", it)
                            launchImageCrop(source)
                        }
                    }
                } else {
                    attach(selectedUris, inputState::addImages)
                }
            } else {
                Log.d("ImagePickButton", "No images selected")
            }
        }

    val videoPickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) attach(selectedUris, inputState::addVideos)
        }

    val audioPickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) attach(selectedUris, inputState::addAudios)
        }

    val filePickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) importScope.launch {
                val documents = uris.mapNotNull { uri ->
                    val (fileName, mime) = importPicked {
                        (filesManager.getFileNameFromUri(uri) ?: "file") to (filesManager.getFileMimeType(uri) ?: "text/plain")
                    }.getOrDefault("file" to "text/plain")
                    if (isAllowedFileType(fileName, mime)) {
                        val localUri = importPicked { filesManager.createChatFilesByContents(listOf(uri)).firstOrNull() }.getOrNull()
                            ?: run {
                                toaster.show(
                                    resources.getString(R.string.chat_input_file_read_failed, fileName),
                                    type = ToastType.Error
                                )
                                return@mapNotNull null
                            }
                        UIMessagePart.Document(url = localUri.toString(), fileName = fileName, mime = mime)
                    } else {
                        toaster.show(
                            resources.getString(R.string.chat_input_unsupported_file_type, fileName),
                            type = ToastType.Error
                        )
                        null
                    }
                }
                if (documents.isNotEmpty()) {
                    inputState.addFiles(documents)
                    onAttachmentAdded()
                }
            }
        }

    return ChatAttachmentPickerActions(
        onTakePicture = onTakePicture,
        onPickImage = { imagePickerLauncher.launch("image/*") },
        onPickVideo = { videoPickerLauncher.launch("video/*") },
        onPickAudio = { audioPickerLauncher.launch("audio/*") },
        onPickFile = { filePickerLauncher.launch(arrayOf("*/*")) },
    )
}
