package me.rerere.rikkahub.ui.pages.imggen

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.ImageAspectRatio
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.data.ai.media.GeneratedMediaStore
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.GenMediaRepository
import me.rerere.videogen.image.editField
import me.rerere.videogen.image.vendor
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

@Serializable
data class GeneratedImage(
    val id: Int,
    val prompt: String,
    val filePath: String,
    val timestamp: Long,
    val model: String
)

@Serializable
data class GeneratedVideo(
    val id: Int,
    val prompt: String,
    val filePath: String,
    val timestamp: Long,
    val model: String
)

/** A generated track in the gallery (generate_music saves it with the chat's files). */
data class GeneratedTrack(
    val id: Int,
    val prompt: String,
    val filePath: String,
    val timestamp: Long,
    val model: String,
)

/** Gallery rows kept outside the images grid: videos and music have their own sections. */
internal fun isImageRow(entity: GenMediaEntity): Boolean =
    entity.type != GenMediaEntity.TYPE_VIDEO_GENERATION && entity.type != GenMediaEntity.TYPE_MUSIC_GENERATION

/** A track's MIME type from its extension, for sharing, saving and playing it. */
internal fun trackMimeType(file: File): String = when (file.extension.lowercase()) {
    "wav" -> "audio/wav"
    "ogg" -> "audio/ogg"
    "flac" -> "audio/flac"
    else -> "audio/mpeg"
}

private fun GenMediaEntity.toGeneratedImage(filesManager: FilesManager): GeneratedImage {
    val imagesDir = filesManager.getImagesDir()
    val fullPath = File(imagesDir, this.path.removePrefix("images/")).absolutePath

    return GeneratedImage(
        id = this.id,
        prompt = this.prompt,
        filePath = fullPath,
        timestamp = this.createAt,
        model = this.modelId
    )
}

/**
 * Pure selection logic backing the gallery orphan purge (#39): given every persisted
 * gen-media row and the images directory, returns the entities whose backing file no
 * longer exists on disk. Resolves each entity's file exactly like [toGeneratedImage] does.
 * Extracted as a top-level function so it's unit-testable without constructing the VM.
 */
internal fun selectOrphanedGenMedia(
    entities: List<GenMediaEntity>,
    imagesDir: File,
): List<GenMediaEntity> =
    entities.filter { entity -> !File(imagesDir, entity.path.removePrefix("images/")).exists() }

/** Where the Images page sends a request: his chosen image service, or the chat image model. */
internal sealed interface ImagePageRoute {
    data object ChatModel : ImagePageRoute
    data class Service(val setting: me.rerere.videogen.image.ImageGenerationProviderSetting) : ImagePageRoute

    /** He chose the service for an edit, but its model takes no source images: the page says so. */
    data class ServiceCantEdit(val setting: me.rerere.videogen.image.ImageGenerationProviderSetting) : ImagePageRoute
}

/**
 * The service chosen in Settings -> Image generation is used when [useService] (the page's
 * default, as in generate_image); an edit needs a model that takes source images.
 */
internal fun imagePageRoute(
    service: me.rerere.videogen.image.ImageGenerationProviderSetting?,
    useService: Boolean,
    editing: Boolean,
): ImagePageRoute = when {
    service == null || !useService -> ImagePageRoute.ChatModel
    editing && service.editField() == null -> ImagePageRoute.ServiceCantEdit(service)
    else -> ImagePageRoute.Service(service)
}

/** A service's images as the items the gallery saves. */
internal fun serviceImageItems(images: List<me.rerere.videogen.media.MediaBytes>): List<ImageGenerationItem> =
    images.map { ImageGenerationItem(data = java.util.Base64.getEncoder().encodeToString(it.bytes), mimeType = it.mimeType) }

/** How a service's images are labelled in the gallery: vendor and model. */
internal fun serviceLabel(setting: me.rerere.videogen.image.ImageGenerationProviderSetting): String =
    "${setting.vendor} \u00b7 ${setting.model}"

class ImgGenVM(
    context: Application,
    val settingsStore: SettingsStore,
    val providerManager: ProviderManager,
    val genMediaRepository: GenMediaRepository,
    private val filesManager: FilesManager,
    private val videoGenRepository: me.rerere.rikkahub.videogen.VideoGenRepository,
) : AndroidViewModel(context) {
    private val _prompt = MutableStateFlow("")
    val prompt: StateFlow<String> = _prompt

    private val _numberOfImages = MutableStateFlow(1)
    val numberOfImages: StateFlow<Int> = _numberOfImages

    private val _aspectRatio = MutableStateFlow(ImageAspectRatio.SQUARE)
    val aspectRatio: StateFlow<ImageAspectRatio> = _aspectRatio

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating
    private var cancelJob: Job? = null

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val _currentGeneratedImages = MutableStateFlow<List<GeneratedImage>>(emptyList())
    val currentGeneratedImages: StateFlow<List<GeneratedImage>> = _currentGeneratedImages

    private val _referenceImages = MutableStateFlow<List<String>>(emptyList())
    val referenceImages: StateFlow<List<String>> = _referenceImages

    /** The image service chosen in Settings -> Image generation, if any. */
    private val _imageService = MutableStateFlow<me.rerere.videogen.image.ImageGenerationProviderSetting?>(null)
    val imageService: StateFlow<me.rerere.videogen.image.ImageGenerationProviderSetting?> = _imageService

    /** Whether the page uses that service (true) or the chat image model (false). */
    private val _useService = MutableStateFlow(true)
    val useService: StateFlow<Boolean> = _useService

    val pager = Pager(
        config = PagingConfig(pageSize = 20, enablePlaceholders = false),
        pagingSourceFactory = { genMediaRepository.getAllMedia() }
    )
    val generatedImages: Flow<PagingData<GeneratedImage>> = pager.flow
        .map { pagingData ->
            pagingData
                // Video rows resolve under filesDir/videos; mapping them here
                // produced a dead tile per generated video (blank preview, Save errored)
                // and a delete that removed the DB row but leaked the mp4. Videos live in
                // their own section (loadGeneratedVideos).
                .filter { entity -> isImageRow(entity) }
                .map { entity -> entity.toGeneratedImage(filesManager) }
        }
        .cachedIn(viewModelScope)

    private val _generatedVideos = MutableStateFlow<List<GeneratedVideo>>(emptyList())
    val generatedVideos: StateFlow<List<GeneratedVideo>> = _generatedVideos

    private val _generatedTracks = MutableStateFlow<List<GeneratedTrack>>(emptyList())
    val generatedTracks: StateFlow<List<GeneratedTrack>> = _generatedTracks

    init {
        purgeOrphanedGenMedia()
        loadGeneratedVideos()
        loadGeneratedTracks()
        loadImageService()
    }

    /** Tracks generate_music saved; the section lists the ones still on disk. */
    fun loadGeneratedTracks() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val filesDir = getApplication<Application>().filesDir
                _generatedTracks.value = genMediaRepository.getAllMediaList()
                    .filter { it.type == GenMediaEntity.TYPE_MUSIC_GENERATION }
                    .mapNotNull { entity ->
                        val file = File(filesDir, entity.path)
                        if (!file.isFile) return@mapNotNull null
                        GeneratedTrack(entity.id, entity.prompt, file.absolutePath, entity.createAt, entity.modelId)
                    }
                    .sortedByDescending { it.timestamp }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load generated tracks", e)
            }
        }
    }

    /** Takes a track out of the gallery; the file stays with the chat that holds it. */
    fun removeTrack(track: GeneratedTrack) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                genMediaRepository.deleteMedia(track.id)
                loadGeneratedTracks()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to remove track ${track.id}", e)
            }
        }
    }

    /**
     * Saves a copy of [file] in the phone's gallery (Movies or Music) and returns where, for the
     * page's message; the failure's reason otherwise.
     */
    internal suspend fun saveToGallery(file: File, mimeType: String, shelf: me.rerere.rikkahub.data.ai.media.MediaExport.Shelf): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                me.rerere.rikkahub.data.ai.media.MediaExport.saveToGallery(getApplication(), file, mimeType, shelf)
                Result.success("${shelf.publicDir}/Axon")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to save ${file.name} to the gallery", e)
                Result.failure(e)
            }
        }

    fun loadImageService() {
        viewModelScope.launch {
            try {
                _imageService.value = videoGenRepository.imageService()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to read the image service", e)
            }
        }
    }

    fun updateUseService(use: Boolean) {
        _useService.value = use
    }

    /** Videos land in filesDir/videos; the gallery section lists the ones still on disk. */
    fun loadGeneratedVideos() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val videosDir = filesManager.getVideosDir()
                val videos = genMediaRepository.getAllMediaList()
                    .filter { it.type == GenMediaEntity.TYPE_VIDEO_GENERATION }
                    .mapNotNull { entity ->
                        val file = File(videosDir, entity.path.removePrefix("videos/"))
                        if (!file.exists()) return@mapNotNull null
                        GeneratedVideo(
                            id = entity.id,
                            prompt = entity.prompt,
                            filePath = file.absolutePath,
                            timestamp = entity.createAt,
                            model = entity.modelId,
                        )
                    }
                    .sortedByDescending { it.timestamp }
                _generatedVideos.value = videos
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load generated videos", e)
            }
        }
    }

    fun deleteVideo(video: GeneratedVideo) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                genMediaRepository.deleteMedia(video.id)
                File(video.filePath).takeIf { it.exists() }?.delete()
                loadGeneratedVideos()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete video ${video.id}", e)
            }
        }
    }

    // One-shot purge of gallery entries whose backing file is missing (#39). Room
    // invalidation refreshes the paging flow automatically, so this needs no extra wiring.
    private fun purgeOrphanedGenMedia() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val entities = genMediaRepository.getAllMediaList()
                    // Video and music rows resolve outside images/ - the image orphan sweep must
                    // not touch them (it would purge every video and track from the gallery).
                    .filter { isImageRow(it) }
                val orphans = selectOrphanedGenMedia(entities, filesManager.getImagesDir())
                orphans.forEach { genMediaRepository.deleteMedia(it.id) }
                if (orphans.isNotEmpty()) {
                    Log.i(TAG, "Purged ${orphans.size} orphaned gallery entries")
                }
            } catch (e: Exception) {
                if (e is CancellationException) return@launch
                Log.e(TAG, "Failed to purge orphaned gallery entries", e)
            }
        }
    }

    fun updatePrompt(prompt: String) {
        _prompt.value = prompt
    }

    fun updateNumberOfImages(count: Int) {
        _numberOfImages.value = count.coerceIn(1, 4)
    }

    fun updateAspectRatio(aspectRatio: ImageAspectRatio) {
        _aspectRatio.value = aspectRatio
    }

    fun addReferenceImages(paths: List<String>) {
        _referenceImages.value = (_referenceImages.value + paths).distinct().take(MAX_REFERENCE_IMAGES)
    }

    fun removeReferenceImage(path: String) {
        _referenceImages.value = _referenceImages.value.filterNot { it == path }
        deleteReferenceFiles(listOf(path))
    }

    fun clearReferenceImages() {
        deleteReferenceFiles(_referenceImages.value)
        _referenceImages.value = emptyList()
    }

    fun clearError() {
        _error.value = null
    }

    fun startNewSession() {
        cancelJob?.cancel()
        clearReferenceImages()
        _prompt.value = ""
        _currentGeneratedImages.value = emptyList()
        _error.value = null
        _isGenerating.value = false
    }

    fun generateImage() {
        if(prompt.value.isBlank()) return
        cancelJob?.cancel()
        cancelJob = viewModelScope.launch {
            try {
                _isGenerating.value = true
                _error.value = null
                _currentGeneratedImages.value = emptyList()

                val route = imagePageRoute(_imageService.value, _useService.value, editing = false)
                if (route is ImagePageRoute.Service) {
                    val requestPrompt = _prompt.value
                    val images = videoGenRepository.generateImages(
                        route.setting, requestPrompt, me.rerere.rikkahub.data.ai.tools.local.shapeFor(_aspectRatio.value), _numberOfImages.value,
                    )
                    collectImageGeneration(
                        images = kotlinx.coroutines.flow.flowOf(*serviceImageItems(images).toTypedArray()),
                        prompt = requestPrompt,
                        modelName = serviceLabel(route.setting),
                    )
                    return@launch
                }

                val settings = settingsStore.settingsFlow.first()
                val model = settings.findModelById(settings.imageGenerationModelId)
                    ?: throw IllegalStateException("No model selected")

                val provider = model.findProvider(settings.providers)
                    ?: throw IllegalStateException("Provider not found")

                val requestPrompt = _prompt.value
                val params = ImageGenerationParams(
                    model = model,
                    prompt = requestPrompt,
                    numOfImages = _numberOfImages.value,
                    aspectRatio = _aspectRatio.value,
                    customHeaders = model.customHeaders,
                    customBody = model.customBodies
                )

                val images = providerManager.getProviderByType(provider)
                    .generateImage(provider, params)

                collectImageGeneration(
                    images = images,
                    prompt = requestPrompt,
                    modelName = model.displayName,
                )
            } catch (e: Exception) {
                if(e is CancellationException) return@launch
                Log.e(TAG, "Failed to generate image", e)
                _error.value = e.message ?: "Unknown error occurred"
            } finally {
                _isGenerating.value = false
            }
        }
    }

    fun editImage() {
        if (prompt.value.isBlank() || referenceImages.value.isEmpty()) return
        cancelJob?.cancel()
        cancelJob = viewModelScope.launch {
            try {
                _isGenerating.value = true
                _error.value = null
                _currentGeneratedImages.value = emptyList()

                when (val route = imagePageRoute(_imageService.value, _useService.value, editing = true)) {
                    is ImagePageRoute.ServiceCantEdit -> throw IllegalStateException(
                        "${serviceLabel(route.setting)} can't edit images. Choose an edit model in Settings -> Image generation, or switch this page to the chat model.",
                    )
                    is ImagePageRoute.Service -> {
                        val requestPrompt = _prompt.value
                        val sourceImages = _referenceImages.value
                        val images = videoGenRepository.editImages(
                            route.setting, requestPrompt, me.rerere.rikkahub.data.ai.tools.local.shapeFor(_aspectRatio.value), _numberOfImages.value, sourceImages,
                        )
                        collectImageGeneration(
                            images = kotlinx.coroutines.flow.flowOf(*serviceImageItems(images).toTypedArray()),
                            prompt = requestPrompt,
                            modelName = serviceLabel(route.setting),
                            type = GenMediaEntity.TYPE_IMAGE_EDIT,
                            sourcePaths = sourceImages.joinToString("\n"),
                        )
                        return@launch
                    }
                    ImagePageRoute.ChatModel -> Unit
                }

                val settings = settingsStore.settingsFlow.first()
                val model = settings.findModelById(settings.imageGenerationModelId)
                    ?: throw IllegalStateException("No model selected")

                val provider = model.findProvider(settings.providers)
                    ?: throw IllegalStateException("Provider not found")

                val requestPrompt = _prompt.value
                val sourceImages = _referenceImages.value
                val params = ImageEditParams(
                    model = model,
                    prompt = requestPrompt,
                    images = sourceImages,
                    numOfImages = _numberOfImages.value,
                    aspectRatio = _aspectRatio.value,
                    customHeaders = model.customHeaders,
                    customBody = model.customBodies
                )

                val images = providerManager.getProviderByType(provider)
                    .editImage(provider, params)

                collectImageGeneration(
                    images = images,
                    prompt = requestPrompt,
                    modelName = model.displayName,
                    type = GenMediaEntity.TYPE_IMAGE_EDIT,
                    sourcePaths = sourceImages.joinToString("\n"),
                )
            } catch (e: Exception) {
                if (e is CancellationException) return@launch
                Log.e(TAG, "Failed to edit image", e)
                _error.value = e.message ?: "Unknown error occurred"
            } finally {
                _isGenerating.value = false
            }
        }
    }

    fun cancelGeneration() {
        cancelJob?.cancel()
    }

    private suspend fun collectImageGeneration(
        images: Flow<ImageGenerationItem>,
        prompt: String,
        modelName: String,
        type: String = GenMediaEntity.TYPE_IMAGE_GENERATION,
        sourcePaths: String? = null,
    ) {
        val finalImages = mutableListOf<GeneratedImage>()
        var previewFile: File? = null
        var finalIndex = 0

        images.collect { item ->
            if (item.partial) {
                previewFile?.delete()
                val imageFile = GeneratedMediaStore.saveImagePreview(
                    filesManager = filesManager,
                    tempFolder = getApplication<Application>().appTempFolder,
                    item = item,
                    modelName = modelName,
                    index = item.partialImageIndex ?: finalIndex,
                )
                previewFile = imageFile
                _currentGeneratedImages.value = finalImages + GeneratedImage(
                    id = 0,
                    prompt = prompt,
                    filePath = imageFile.absolutePath,
                    timestamp = System.currentTimeMillis(),
                    model = modelName
                )
            } else {
                previewFile?.delete()
                previewFile = null
                val imageFile = GeneratedMediaStore.saveImageToStorage(
                    filesManager = filesManager,
                    genMediaRepository = genMediaRepository,
                    item = item,
                    prompt = prompt,
                    modelName = modelName,
                    index = finalIndex,
                    type = type,
                    sourcePaths = sourcePaths,
                )
                finalImages.add(
                    GeneratedImage(
                        id = 0, // Will be updated after database insertion
                        prompt = prompt,
                        filePath = imageFile.absolutePath,
                        timestamp = System.currentTimeMillis(),
                        model = modelName
                    )
                )
                finalIndex++
                _currentGeneratedImages.value = finalImages.toList()
            }
        }
    }

    fun deleteImage(image: GeneratedImage) {
        viewModelScope.launch {
            try {
                // Delete from database first
                genMediaRepository.deleteMedia(image.id)

                // Then delete the file
                val file = File(image.filePath)
                if (file.exists()) {
                    file.delete()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to delete image", e)
                _error.value = "Failed to delete image"
            }
        }
    }

    suspend fun deleteImages(images: List<GeneratedImage>): List<GeneratedImage> =
        withContext(Dispatchers.IO) {
            images.filter { image ->
                try {
                    val file = File(image.filePath)
                    check(!file.exists() || file.delete()) { "Failed to delete image file" }
                    genMediaRepository.deleteMedia(image.id)
                    false
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to delete image ${image.id}", e)
                    true
                }
            }
        }

    private fun deleteReferenceFiles(paths: List<String>) {
        viewModelScope.launch {
            paths.forEach { path ->
                val file = File(path)
                if (file.exists()) {
                    file.delete()
                }
            }
        }
    }

    companion object {
        private const val TAG = "ImgGenVM"
        private const val MAX_REFERENCE_IMAGES = 16
    }
}
