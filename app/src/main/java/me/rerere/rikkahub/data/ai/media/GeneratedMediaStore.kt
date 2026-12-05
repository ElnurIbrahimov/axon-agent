package me.rerere.rikkahub.data.ai.media

import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.rikkahub.data.db.entity.GenMediaEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.GenMediaRepository
import java.io.File

/**
 * Shared save path for generated media. Extracted from ImgGenVM so both the gallery UI and
 * agent tools write through one place: FilesManager for bytes, then GenMediaRepository for
 * the gallery row. Filename building and entity construction are pure and unit-tested; the
 * byte write delegates to FilesManager.createImageFileFromBase64.
 */

/**
 * Makes a model display name safe to use as a single filename component (#39). Model
 * display names can contain path separators (e.g. an OpenRouter id like
 * "google/gemini-2.5-flash-image-preview"), which would otherwise make `File(dir, name)`
 * write into a subdirectory the DB never records.
 */
internal fun sanitizeFilenameComponent(name: String): String =
    name.map { c -> if (c in FILENAME_UNSAFE_CHARS || c.isISOControl()) '_' else c }.joinToString("")

private val FILENAME_UNSAFE_CHARS = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

/** Pure: builds the on-disk filename for one generated image. */
internal fun buildImageFilename(timestamp: Long, modelName: String, index: Int): String =
    "${timestamp}_${sanitizeFilenameComponent(modelName)}_${index}.png"

/** Pure: builds the gallery row for one generated image. */
internal fun buildGenMediaEntity(
    relativePath: String,
    modelId: String,
    prompt: String,
    createAt: Long,
    type: String,
    sourcePaths: String?,
): GenMediaEntity = GenMediaEntity(
    path = relativePath,
    modelId = modelId,
    prompt = prompt,
    createAt = createAt,
    type = type,
    sourcePaths = sourcePaths,
)

internal object GeneratedMediaStore {
    /** Saves a streaming partial frame to the temp folder (never the gallery). */
    fun saveImagePreview(
        filesManager: FilesManager,
        tempFolder: File,
        item: ImageGenerationItem,
        modelName: String,
        index: Int,
    ): File {
        val timestamp = System.currentTimeMillis()
        val safeModelName = sanitizeFilenameComponent(modelName)
        val imageFile = File(tempFolder, "imggen_${timestamp}_${safeModelName}_${index}.png")
        return filesManager.createImageFileFromBase64(item.data, imageFile.absolutePath)
    }

    /**
     * Persists a final generated image: bytes into `filesDir/images`, row into the gallery.
     * Returns the created file. [modelName] doubles as the gallery row's modelId, matching
     * the existing ImgGen behaviour.
     */
    suspend fun saveImageToStorage(
        filesManager: FilesManager,
        genMediaRepository: GenMediaRepository,
        item: ImageGenerationItem,
        prompt: String,
        modelName: String,
        index: Int,
        type: String = GenMediaEntity.TYPE_IMAGE_GENERATION,
        sourcePaths: String? = null,
    ): File {
        val imagesDir = filesManager.getImagesDir()
        val timestamp = System.currentTimeMillis()
        val base = buildImageFilename(timestamp, modelName, index).removeSuffix(".png")
        // Two saves in the same millisecond produced the same
        // filename: the second overwrote the first's bytes while both gallery rows kept
        // their own paths. Suffix the collision instead of clobbering.
        var filename = "$base.png"
        var bump = 1
        while (File(imagesDir, filename).exists()) {
            filename = "${base}_$bump.png"
            bump++
        }
        val imageFile = File(imagesDir, filename)

        val createdFile = filesManager.createImageFileFromBase64(item.data, imageFile.absolutePath)

        // Bookkeeping after the paid image is saved: a gallery row that can't be written never
        // turns the image he paid for into a failure (it is still returned and shown in the chat).
        try {
            genMediaRepository.insertMedia(
                buildGenMediaEntity(
                    relativePath = "images/${imageFile.name}",
                    modelId = modelName,
                    prompt = prompt,
                    createAt = timestamp,
                    type = type,
                    sourcePaths = sourcePaths,
                )
            )
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("GeneratedMediaStore", "gallery row for ${imageFile.name} failed", e)
        }
        return createdFile
    }
}
