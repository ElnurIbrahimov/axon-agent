package me.rerere.rikkahub.ui.pages.imggen

import androidx.compose.material3.LoadingIndicator
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ContainedLoadingIndicator
import me.rerere.rikkahub.ui.components.ui.AppFilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import me.rerere.rikkahub.ui.components.ui.AppTextField
import androidx.compose.material3.SheetState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.LoadState
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemContentType
import androidx.paging.compose.itemKey
import coil3.compose.AsyncImage
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ModelType
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.common.android.appTempFolder
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Colors
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.Image03
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Video01
import me.rerere.hugeicons.stroke.MusicNote01
import me.rerere.hugeicons.stroke.Share01
import me.rerere.hugeicons.stroke.Download04
import me.rerere.hugeicons.stroke.Tools
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.FileUtils
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.rikkahub.ui.components.ui.FormItem
import me.rerere.rikkahub.ui.components.ui.ImagePreviewDialog
import me.rerere.rikkahub.ui.components.ui.OutlinedNumberInput
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.ImageUtils
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import java.io.File
import kotlin.uuid.Uuid
import me.rerere.rikkahub.ui.components.ui.AppBottomSheet
import me.rerere.rikkahub.ui.components.ui.AppDangerButton
import me.rerere.rikkahub.ui.components.ui.AppCard
import me.rerere.rikkahub.ui.components.ui.AppPage
import me.rerere.rikkahub.ui.components.ui.AppPageDefaults
import me.rerere.rikkahub.ui.components.ui.AppPrimaryButton
import me.rerere.rikkahub.ui.components.ui.AppQuietButton
import me.rerere.rikkahub.ui.components.ui.EmptyState
import me.rerere.rikkahub.ui.theme.appSurfaces
import me.rerere.rikkahub.utils.minus

@Composable
fun ImageGenPage(
    modifier: Modifier = Modifier,
    vm: ImgGenVM = koinViewModel()
) {
    val pagerState = rememberPagerState { 2 }
    val scope = rememberCoroutineScope()

    val isGenerating by vm.isGenerating.collectAsStateWithLifecycle()
    var showCancelDialog by remember { mutableStateOf(false) }
    BackHandler(isGenerating) {
        showCancelDialog = true
    }
    if (showCancelDialog) {
        CancelDialog(
            onDismiss = { showCancelDialog = false },
            onConfirm = {
                showCancelDialog = false
                vm.cancelGeneration()
            }
        )
    }

    AppPage(
        title = stringResource(R.string.imggen_page_title),
        modifier = modifier,
        actions = {
            IconButton(onClick = vm::startNewSession) {
                Icon(
                    imageVector = HugeIcons.Add01,
                    contentDescription = stringResource(R.string.accessibility_new_session)
                )
            }
        },
        bottomBar = {
            BottomBar(pagerState, scope)
        },
    ) { innerPadding ->
        // Each page keeps its own 16dp margin, so the pager takes the padding without the
        // page margin (a margin on the pager would clip the cards' shadows).
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.padding(innerPadding - PaddingValues(horizontal = AppPageDefaults.HorizontalPadding))
        ) { page ->
            when (page) {
                0 -> ImageGenScreen(vm = vm)
                1 -> ImageGalleryScreen(vm = vm, isActive = pagerState.currentPage == 1)
            }
        }
    }
}

@Composable
private fun CancelDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MaterialTheme.appSurfaces.card,
        tonalElevation = 0.dp,
        title = { Text(stringResource(R.string.imggen_page_cancel_generation_title)) },
        text = { Text(stringResource(R.string.imggen_page_cancel_generation_message)) },
        confirmButton = {
            AppPrimaryButton(onClick = onConfirm) {
                Text(stringResource(R.string.imggen_page_confirm))
            }
        },
        dismissButton = {
            AppQuietButton(onClick = onDismiss) {
                Text(stringResource(R.string.imggen_page_cancel))
            }
        }
    )
}

@Composable
private fun BottomBar(
    pagerState: PagerState,
    scope: CoroutineScope
) {
    NavigationBar {
        NavigationBarItem(
            selected = 0 == pagerState.currentPage,
            label = {
                Text(stringResource(R.string.imggen_page_title))
            },
            icon = {
                Icon(HugeIcons.Colors, null)
            },
            onClick = {
                scope.launch {
                    pagerState.animateScrollToPage(0)
                }
            }
        )

        NavigationBarItem(
            selected = 1 == pagerState.currentPage,
            label = {
                Text(stringResource(R.string.imggen_page_gallery))
            },
            icon = {
                Icon(HugeIcons.Image03, null)
            },
            onClick = {
                scope.launch {
                    pagerState.animateScrollToPage(1)
                }
            }
        )
    }
}

@Composable
private fun ImageGenScreen(
    vm: ImgGenVM,
) {
    val prompt by vm.prompt.collectAsStateWithLifecycle()
    val numberOfImages by vm.numberOfImages.collectAsStateWithLifecycle()
    val aspectRatio by vm.aspectRatio.collectAsStateWithLifecycle()
    val isGenerating by vm.isGenerating.collectAsStateWithLifecycle()
    val currentGeneratedImages by vm.currentGeneratedImages.collectAsStateWithLifecycle()
    val referenceImages by vm.referenceImages.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    val settings by vm.settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var showSettingsSheet by remember { mutableStateOf(false) }
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)

    LaunchedEffect(error) {
        error?.let { errorMessage ->
            toaster.show(message = errorMessage, type = ToastType.Error)
            vm.clearError()
        }
    }

    Column(
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
            .imePadding()
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                (0 until minOf(2, currentGeneratedImages.size)).forEach { index ->
                    val image = currentGeneratedImages[index]
                    var showPreview by remember { mutableStateOf(false) }
                    AsyncImage(
                        model = File(image.filePath),
                        contentDescription = null,
                        modifier = Modifier
                            .weight(1f)
                            .aspectRatio(1f)
                            .clip(MaterialTheme.shapes.extraSmall)
                            .clickable { showPreview = true },
                        contentScale = ContentScale.Crop
                    )

                    if (showPreview) {
                        ImagePreviewDialog(
                            images = listOf(image.filePath),
                            onDismissRequest = { showPreview = false },
                        )
                    }
                }
            }
            if (isGenerating) {
                ContainedLoadingIndicator(
                    modifier = Modifier.align(Alignment.Center)
                )
            }
        }
        InputBar(
            prompt = prompt,
            vm = vm,
            isGenerating = isGenerating,
            referenceImages = referenceImages,
            settings = settings,
            onShowSettings = { showSettingsSheet = true },
            modifier = Modifier
        )
    }

    if (showSettingsSheet) {
        SettingsBottomSheet(
            vm = vm,
            settings = settings,
            numberOfImages = numberOfImages,
            aspectRatio = aspectRatio,
            scope = scope,
            sheetState = sheetState,
            onDismiss = { showSettingsSheet = false }
        )
    }
}

@Composable
private fun InputBar(
    prompt: String,
    vm: ImgGenVM,
    isGenerating: Boolean,
    referenceImages: List<String>,
    settings: Settings,
    onShowSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val imagePickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) {
                scope.launch {
                    val paths = selectedUris.mapNotNull { uri ->
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val bitmap = ImageUtils.loadOptimizedBitmap(context, uri, maxSize = 2048)
                                    ?: error("Failed to decode image")
                                val pngBytes = FileUtils.compressBitmapToPng(bitmap)
                                bitmap.recycle()
                                val file = File(context.appTempFolder, "imggen_ref_${Uuid.random()}.png")
                                file.writeBytes(pngBytes)
                                file.absolutePath
                            }.getOrNull()
                        }
                    }
                    vm.addReferenceImages(paths)
                }
            }
        }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (referenceImages.isNotEmpty()) {
            ReferenceImagesRow(
                images = referenceImages,
                onRemove = vm::removeReferenceImage
            )
        }

        AppTextField(
            value = prompt,
            onValueChange = vm::updatePrompt,
            placeholder = { Text(stringResource(R.string.imggen_page_prompt_placeholder)) },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 140.dp),
            minLines = 1,
            maxLines = 5,
            shape = MaterialTheme.shapes.large,
            textStyle = MaterialTheme.typography.bodySmall,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ModelSelector(
                modelId = settings.imageGenerationModelId,
                providers = settings.providers,
                type = ModelType.IMAGE,
                onlyIcon = true,
                onSelect = { model ->
                    scope.launch {
                        vm.settingsStore.update { oldSettings ->
                            oldSettings.copy(imageGenerationModelId = model.id)
                        }
                    }
                }
            )

            IconButton(
                onClick = onShowSettings
            ) {
                Icon(HugeIcons.Tools, stringResource(R.string.settings))
            }

            IconButton(
                onClick = { imagePickerLauncher.launch("image/*") }
            ) {
                Icon(
                    imageVector = HugeIcons.Add01,
                    contentDescription = stringResource(R.string.accessibility_add_reference_image)
                )
            }

            Spacer(modifier = Modifier.weight(1f))

            val canSend = prompt.isNotBlank()
            Surface(
                onClick = {
                    if (!isGenerating) {
                        if (referenceImages.isEmpty()) {
                            vm.generateImage()
                        } else {
                            vm.editImage()
                        }
                    } else {
                        vm.cancelGeneration()
                    }
                },
                enabled = isGenerating || canSend,
                modifier = Modifier.size(40.dp),
                shape = CircleShape,
                color = when {
                    isGenerating -> MaterialTheme.colorScheme.errorContainer
                    !canSend -> MaterialTheme.colorScheme.surfaceContainerHigh
                    else -> MaterialTheme.colorScheme.primary
                },
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (isGenerating) HugeIcons.Cancel01 else HugeIcons.ArrowUp02,
                        contentDescription = stringResource(R.string.imggen_page_generate_image),
                        tint = when {
                            isGenerating -> MaterialTheme.colorScheme.onErrorContainer
                            !canSend -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                            else -> MaterialTheme.colorScheme.onPrimary
                        },
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ReferenceImagesRow(
    images: List<String>,
    onRemove: (String) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        images.forEach { image ->
            Surface(
                modifier = Modifier.size(56.dp),
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Box {
                    AsyncImage(
                        model = File(image),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )

                    Surface(
                        onClick = { onRemove(image) },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(3.dp)
                            .size(20.dp),
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = HugeIcons.Delete01,
                                contentDescription = stringResource(R.string.imggen_page_delete),
                                tint = MaterialTheme.colorScheme.inverseOnSurface,
                                modifier = Modifier.size(12.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageGalleryScreen(
    vm: ImgGenVM,
    isActive: Boolean,
) {
    val generatedImages = vm.generatedImages.collectAsLazyPagingItems()
        val videos by vm.generatedVideos.collectAsStateWithLifecycle()
    val tracks by vm.generatedTracks.collectAsStateWithLifecycle()
    val resources = androidx.compose.ui.platform.LocalResources.current
    // Hoisted so the grid-item onClick can use it (stringResource is not
    // callable from non-composable lambdas).
    val promptCopiedLabel = stringResource(R.string.imggen_page_prompt_copied)
    val context = LocalContext.current
    val filesManager: FilesManager = koinInject()
    @Suppress("DEPRECATION")  // LocalClipboard requires a suspend-friendly callsite refactor
    val clipboardManager = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val pullToRefreshState = rememberPullToRefreshState()
    var selectionMode by remember { mutableStateOf(false) }
    var selectedImages by remember { mutableStateOf<Map<Int, GeneratedImage>>(emptyMap()) }
    var showDeleteDialog by remember { mutableStateOf(false) }
    var isDeleting by remember { mutableStateOf(false) }
    // Full-protocol round - single-item deletes fired instantly on 20-32dp targets
    // while the bulk flow confirms; an accidental thumb tap destroyed a paid
    // generation. Route both through a confirm.
    var pendingImageDelete by remember { mutableStateOf<GeneratedImage?>(null) }
    var pendingVideoDelete by remember { mutableStateOf<GeneratedVideo?>(null) }
    var pendingTrackRemove by remember { mutableStateOf<GeneratedTrack?>(null) }

    /** A copy in the phone's gallery, with a toast saying where (or why not). */
    fun saveToGallery(file: File, mimeType: String, shelf: me.rerere.rikkahub.data.ai.media.MediaExport.Shelf) {
        scope.launch {
            vm.saveToGallery(file, mimeType, shelf).fold(
                onSuccess = { where -> toaster.show(message = resources.getString(R.string.imggen_page_saved_to_gallery, where), type = ToastType.Success) },
                onFailure = { e -> toaster.show(message = resources.getString(R.string.imggen_page_save_to_gallery_failed, e.message ?: e.javaClass.simpleName), type = ToastType.Error) },
            )
        }
    }

    fun clearSelection() {
        selectionMode = false
        selectedImages = emptyMap()
        showDeleteDialog = false
    }

    fun toggleSelection(image: GeneratedImage) {
        if (!isDeleting) {
            selectedImages = if (image.id in selectedImages) {
                selectedImages - image.id
            } else {
                selectedImages + (image.id to image)
            }
        }
    }

    BackHandler(enabled = isActive && selectionMode) {
        if (!isDeleting) clearSelection()
    }
    LaunchedEffect(isActive) {
        if (!isActive && !isDeleting) clearSelection()
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteDialog = false },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            title = { Text(stringResource(R.string.imggen_page_delete_images_title)) },
            text = { Text(stringResource(R.string.imggen_page_delete_images_message, selectedImages.size)) },
            confirmButton = {
                AppDangerButton(onClick = {
                    showDeleteDialog = false
                    isDeleting = true
                    val images = selectedImages.values.toList()
                    scope.launch {
                        try {
                            val failed = vm.deleteImages(images)
                            selectedImages = failed.associateBy { it.id }
                            selectionMode = failed.isNotEmpty()
                            toaster.show(
                                message = if (failed.isEmpty()) context.getString(R.string.imggen_page_delete_images_success, images.size)
                                else context.getString(
                                    R.string.imggen_page_delete_images_failed,
                                    images.size - failed.size,
                                    failed.size
                                ),
                                type = if (failed.isEmpty()) ToastType.Success else ToastType.Error
                            )
                        } finally {
                            isDeleting = false
                        }
                    }
                }) { Text(stringResource(R.string.imggen_page_delete)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { showDeleteDialog = false }) { Text(stringResource(R.string.imggen_page_cancel)) }
            }
        )
    }

    pendingImageDelete?.let { image ->
        AlertDialog(
            onDismissRequest = { pendingImageDelete = null },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            title = { Text(stringResource(R.string.imggen_page_delete)) },
            text = { Text(stringResource(R.string.imggen_page_delete_image_message)) },
            confirmButton = {
                AppDangerButton(onClick = {
                    pendingImageDelete = null
                    vm.deleteImage(image)
                }) { Text(stringResource(R.string.imggen_page_delete)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { pendingImageDelete = null }) { Text(stringResource(R.string.imggen_page_cancel)) }
            }
        )
    }

    pendingTrackRemove?.let { track ->
        AlertDialog(
            onDismissRequest = { pendingTrackRemove = null },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            title = { Text(stringResource(R.string.imggen_page_delete)) },
            text = { Text(stringResource(R.string.imggen_page_remove_track_message)) },
            confirmButton = {
                AppDangerButton(onClick = {
                    pendingTrackRemove = null
                    vm.removeTrack(track)
                }) { Text(stringResource(R.string.imggen_page_delete)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { pendingTrackRemove = null }) { Text(stringResource(R.string.imggen_page_cancel)) }
            }
        )
    }

    pendingVideoDelete?.let { video ->
        AlertDialog(
            onDismissRequest = { pendingVideoDelete = null },
            containerColor = MaterialTheme.appSurfaces.card,
            tonalElevation = 0.dp,
            title = { Text(stringResource(R.string.imggen_page_delete)) },
            text = { Text(stringResource(R.string.imggen_page_delete_video_message)) },
            confirmButton = {
                AppDangerButton(onClick = {
                    pendingVideoDelete = null
                    vm.deleteVideo(video)
                }) { Text(stringResource(R.string.imggen_page_delete)) }
            },
            dismissButton = {
                AppQuietButton(onClick = { pendingVideoDelete = null }) { Text(stringResource(R.string.imggen_page_cancel)) }
            }
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        if (selectionMode) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                AppQuietButton(onClick = { clearSelection() }, enabled = !isDeleting) {
                    Text(stringResource(R.string.imggen_page_cancel))
                }
                Text(
                    if (isDeleting) stringResource(R.string.imggen_page_deleting)
                    else stringResource(R.string.imggen_page_selected_count, selectedImages.size)
                )
                AppQuietButton(
                    onClick = { showDeleteDialog = true },
                    enabled = selectedImages.isNotEmpty() && !isDeleting
                ) { Text(stringResource(R.string.imggen_page_delete)) }
            }
        }

        MediaFileSection(
            title = stringResource(R.string.imggen_page_videos),
            icon = HugeIcons.Video01,
            entries = videos,
            key = { it.id },
            prompt = { it.prompt },
            onPlay = { video -> openVideoFile(context, File(video.filePath)) },
            onShare = { video -> shareMediaFile(context, File(video.filePath), "video/mp4") },
            onSave = { video -> saveToGallery(File(video.filePath), "video/mp4", me.rerere.rikkahub.data.ai.media.MediaExport.Shelf.MOVIES) },
            onDelete = { video -> pendingVideoDelete = video }
        )

        MediaFileSection(
            title = stringResource(R.string.imggen_page_music),
            icon = HugeIcons.MusicNote01,
            entries = tracks,
            key = { it.id },
            prompt = { it.prompt },
            onPlay = { track -> openTrackFile(context, File(track.filePath)) },
            onShare = { track -> File(track.filePath).let { shareMediaFile(context, it, trackMimeType(it)) } },
            onSave = { track -> File(track.filePath).let { saveToGallery(it, trackMimeType(it), me.rerere.rikkahub.data.ai.media.MediaExport.Shelf.MUSIC) } },
            onDelete = { track -> pendingTrackRemove = track }
        )

        PullToRefreshBox(
            // Drive the indicator from the paging refresh state instead of
            // the hardcoded false it used to be.
            isRefreshing = generatedImages.loadState.refresh is LoadState.Loading,
            onRefresh = { generatedImages.refresh() },
            state = pullToRefreshState
        ) {
            if (generatedImages.itemCount == 0 &&
                generatedImages.loadState.refresh is LoadState.Loading
            ) {
                // First-page load in flight: the empty state used to flash
                // on every visit before the pager emitted its first page.
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    LoadingIndicator()
                }
            } else if (generatedImages.itemCount == 0) {
                EmptyState(
                    icon = HugeIcons.Image03,
                    text = stringResource(R.string.imggen_page_no_generated_images),
                )
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    contentPadding = PaddingValues(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(
                        count = generatedImages.itemCount,
                        key = generatedImages.itemKey { it.id },
                        contentType = generatedImages.itemContentType { "GeneratedImage" }
                    ) { index ->
                        val image = generatedImages[index]
                        image?.let {
                            var showPreview by remember { mutableStateOf(false) }

                            // The tap target sits inside the card, so its ripple follows the corners.
                            AppCard(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .then(
                                        if (it.id in selectedImages) {
                                            Modifier.border(2.dp, MaterialTheme.colorScheme.primary, MaterialTheme.shapes.large)
                                        } else {
                                            Modifier
                                        }
                                    ),
                                contentPadding = PaddingValues(0.dp),
                            ) {
                                Column(
                                    modifier = Modifier.combinedClickable(
                                        onClick = {
                                            if (selectionMode) toggleSelection(it) else showPreview = true
                                        },
                                        onLongClick = {
                                            if (!isDeleting) {
                                                selectionMode = true
                                                selectedImages = selectedImages + (it.id to it)
                                            }
                                        },
                                        onLongClickLabel = stringResource(R.string.imggen_page_select_image)
                                    )
                                ) {
                                    Box {
                                        AsyncImage(
                                            model = File(it.filePath),
                                            contentDescription = null,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .aspectRatio(1f),
                                            contentScale = ContentScale.Crop
                                        )
                                        if (selectionMode) {
                                            Checkbox(
                                                checked = it.id in selectedImages,
                                                onCheckedChange = { _ -> toggleSelection(it) },
                                                enabled = !isDeleting,
                                                modifier = Modifier.align(Alignment.TopEnd)
                                            )
                                        }
                                    }

                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Column {
                                            Text(
                                                text = it.model,
                                                style = MaterialTheme.typography.labelSmall,
                                                // Small text: the accent text colour reads on the card where primary would not.
                                                color = MaterialTheme.appSurfaces.onAccentContainer
                                            )
                                            Text(
                                                text = it.prompt.take(20) + if (it.prompt.length > 20) "..." else "",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 2
                                            )
                                        }

                                        if (!selectionMode) Row {
                                            IconButton(
                                                onClick = {
                                                    clipboardManager.setText(AnnotatedString(it.prompt))
                                                    toaster.show(
                                                        message = promptCopiedLabel,
                                                        type = ToastType.Success
                                                    )
                                                },
                                                modifier = Modifier.size(32.dp)
                                            ) {
                                                Icon(
                                                    imageVector = HugeIcons.Copy01,
                                                    contentDescription = stringResource(R.string.accessibility_copy_prompt),
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }

                                            IconButton(
                                                onClick = {
                                                    scope.launch {
                                                        if (!File(it.filePath).exists()) {
                                                            toaster.show(
                                                                message = context.getString(R.string.imggen_page_image_missing),
                                                                type = ToastType.Error
                                                            )
                                                            return@launch
                                                        }
                                                        try {
                                                            filesManager.saveMessageImage(context, "file://${it.filePath}")
                                                            toaster.show(
                                                                message = context.getString(R.string.imggen_page_image_saved_success),
                                                                type = ToastType.Success
                                                            )
                                                        } catch (e: Exception) {
                                                            toaster.show(
                                                                message = context.getString(
                                                                    R.string.imggen_page_save_failed,
                                                                    e.message
                                                                ),
                                                                type = ToastType.Error
                                                            )
                                                        }
                                                    }
                                                },
                                                modifier = Modifier.size(32.dp)
                                            ) {
                                                Icon(
                                                    imageVector = HugeIcons.FloppyDisk,
                                                    contentDescription = stringResource(R.string.imggen_page_save),
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }

                                            IconButton(
                                                onClick = { pendingImageDelete = it },
                                                modifier = Modifier.size(32.dp)
                                            ) {
                                                Icon(
                                                    imageVector = HugeIcons.Delete01,
                                                    contentDescription = stringResource(R.string.imggen_page_delete),
                                                    modifier = Modifier.size(16.dp),
                                                    tint = MaterialTheme.colorScheme.error
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            if (showPreview) {
                                ImagePreviewDialog(
                                    images = listOf(it.filePath),
                                    onDismissRequest = { showPreview = false }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsBottomSheet(
    vm: ImgGenVM,
    settings: Settings,
    numberOfImages: Int,
    aspectRatio: ImageAspectRatio,
    scope: CoroutineScope,
    sheetState: SheetState,
    onDismiss: () -> Unit
) {
    AppBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = stringResource(R.string.imggen_page_settings_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            // The service chosen in Settings -> Image generation, as an option beside the chat model.
            val imageService by vm.imageService.collectAsStateWithLifecycle()
            val useService by vm.useService.collectAsStateWithLifecycle()
            imageService?.let { service ->
                FormItem(
                    label = { Text(stringResource(R.string.imggen_page_service)) },
                    description = { Text(stringResource(R.string.imggen_page_service_desc)) }
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        AppFilterChip(
                            selected = useService,
                            onClick = { vm.updateUseService(true) },
                            label = { Text(serviceLabel(service)) }
                        )
                        AppFilterChip(
                            selected = !useService,
                            onClick = { vm.updateUseService(false) },
                            label = { Text(stringResource(R.string.imggen_page_service_chat_model)) }
                        )
                    }
                }
            }

            FormItem(
                label = { Text(stringResource(R.string.imggen_page_model_selection)) },
                description = { Text(stringResource(R.string.imggen_page_model_selection_desc)) }
            ) {
                ModelSelector(
                    modelId = settings.imageGenerationModelId,
                    providers = settings.providers,
                    type = ModelType.IMAGE,
                    onlyIcon = false,
                    onSelect = { model ->
                        scope.launch {
                            vm.settingsStore.update { oldSettings ->
                                oldSettings.copy(imageGenerationModelId = model.id)
                            }
                        }
                    }
                )
            }

            FormItem(
                label = { Text(stringResource(R.string.imggen_page_generation_count)) },
                description = { Text(stringResource(R.string.imggen_page_generation_count_desc)) }
            ) {
                OutlinedNumberInput(
                    value = numberOfImages,
                    onValueChange = vm::updateNumberOfImages,
                    modifier = Modifier.width(120.dp)
                )
            }

            FormItem(
                label = { Text(stringResource(R.string.imggen_page_aspect_ratio)) },
                description = { Text(stringResource(R.string.imggen_page_aspect_ratio_desc)) }
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    ImageAspectRatio.entries.forEach { ratio ->
                        AppFilterChip(
                            selected = aspectRatio == ratio,
                            onClick = { vm.updateAspectRatio(ratio) },
                            label = {
                                Text(
                                    stringResource(
                                        when (ratio) {
                                            ImageAspectRatio.SQUARE -> R.string.imggen_page_aspect_ratio_square
                                            ImageAspectRatio.LANDSCAPE -> R.string.imggen_page_aspect_ratio_landscape
                                            ImageAspectRatio.PORTRAIT -> R.string.imggen_page_aspect_ratio_portrait
                                        }
                                    )
                                )
                            }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

/** A row of finished videos or songs: play, share, save to the phone's gallery, delete. */
@Composable
private fun <T> MediaFileSection(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    entries: List<T>,
    key: (T) -> Any,
    prompt: (T) -> String,
    onPlay: (T) -> Unit,
    onShare: (T) -> Unit,
    onSave: (T) -> Unit,
    onDelete: (T) -> Unit,
) {
    if (entries.isEmpty()) return
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
            )
            Spacer(Modifier.weight(1f))
            Text(
                text = entries.size.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(6.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(entries, key = key) { video ->
                Surface(
                    onClick = { onPlay(video) },
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.size(width = 132.dp, height = 88.dp),
                ) {
                    Box {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(8.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Icon(
                                imageVector = HugeIcons.Play,
                                contentDescription = null,
                                modifier = Modifier.size(28.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = prompt(video),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall,
                                textAlign = TextAlign.Center,
                            )
                        }
                        Row(
                            modifier = Modifier.align(Alignment.TopStart).padding(3.dp),
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            MediaCornerButton(HugeIcons.Share01, stringResource(R.string.share)) { onShare(video) }
                            MediaCornerButton(HugeIcons.Download04, stringResource(R.string.imggen_page_save_to_gallery)) { onSave(video) }
                        }
                        Surface(
                            onClick = { onDelete(video) },
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(3.dp)
                                .size(20.dp),
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = HugeIcons.Delete01,
                                    contentDescription = stringResource(R.string.imggen_page_delete),
                                    tint = MaterialTheme.colorScheme.inverseOnSurface,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** A small round button on a media card's corner. */
@Composable
private fun MediaCornerButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.size(20.dp),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.inverseOnSurface,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

/** The share sheet for a finished video or song, sent as the file itself. */
private fun shareMediaFile(context: Context, file: File, mimeType: String) {
    runCatching { context.startActivity(me.rerere.rikkahub.data.ai.media.MediaExport.shareIntent(context, file, mimeType).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        .onFailure { android.util.Log.w("ImgGenPage", "share failed for ${file.name}", it) }
}

/** Play a saved track in whatever player the phone offers. */
private fun openTrackFile(context: Context, file: File) {
    runCatching { context.startActivity(me.rerere.rikkahub.data.ai.media.MediaExport.viewIntent(context, file, trackMimeType(file))) }
        .onFailure {
            Toast.makeText(context, context.getString(R.string.imggen_no_audio_app), Toast.LENGTH_SHORT).show()
        }
}

/** Open a saved generated video in whatever player the device offers. */
private fun openVideoFile(context: Context, file: File) {
    val intent = me.rerere.rikkahub.data.ai.media.MediaExport.viewIntent(context, file, "video/mp4")
    // L7-F7 - no player / no handler used to crash with ActivityNotFoundException.
    // try/catch (not resolveActivity): package visibility on API 30+ can hide a
    // perfectly good handler from resolve queries.
    runCatching { context.startActivity(intent) }
        .onFailure {
            Toast.makeText(context, context.getString(R.string.imggen_no_video_app), Toast.LENGTH_SHORT).show()
        }
}
