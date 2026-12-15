package me.rerere.rikkahub.data.files

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.core.net.toFile
import androidx.core.net.toUri
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.utils.exportImage
import me.rerere.rikkahub.utils.exportImageFile
import me.rerere.rikkahub.utils.getActivity
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

class FilesManager(
    private val context: Context,
    private val repository: FilesRepository,
    private val appScope: AppScope,
) {
    companion object {
        private const val TAG = "FilesManager"

        /** How long a deleted chat file waits in the trash: well past the in-app undo window. */
        const val CHAT_TRASH_RETENTION_MS = 10L * 60 * 1000

        /** How long the Clean toast offers Undo: a little less than the trash keeps the files. */
        const val CLEAN_UNDO_TOAST_MS = CHAT_TRASH_RETENTION_MS - 30_000

        /** Files → Clean never touches a file changed this recently, whatever the range. */
        const val CLEAN_SKIPS_FRESH_MS = 10L * 60 * 1000
    }

    suspend fun saveManagedFromUri(
        folder: String,
        uri: Uri,
        displayName: String? = null,
        mimeType: String? = null,
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val resolvedName = displayName ?: getFileNameFromUri(uri) ?: "file"
        val resolvedMime = mimeType ?: getFileMimeType(uri) ?: "application/octet-stream"
        val target = createTargetFile(folder, resolvedName, resolvedMime)
        context.contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = resolvedName,
            mimeType = resolvedMime,
        )
    }

    suspend fun saveManagedFromBytes(
        folder: String,
        bytes: ByteArray,
        displayName: String,
        mimeType: String = "application/octet-stream",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        target.writeBytes(bytes)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    suspend fun saveManagedText(
        folder: String,
        text: String,
        displayName: String = "pasted_text.txt",
        mimeType: String = "text/plain",
    ): ManagedFileEntity = withContext(Dispatchers.IO) {
        val target = createTargetFile(folder, displayName, mimeType)
        target.writeText(text)
        createManagedFileEntity(
            folder = folder,
            file = target,
            displayName = displayName,
            mimeType = mimeType,
        )
    }

    fun observe(folder: String = FileFolders.UPLOAD): Flow<List<ManagedFileEntity>> =
        repository.listByFolder(folder)

    suspend fun list(folder: String = FileFolders.UPLOAD): List<ManagedFileEntity> =
        repository.listByFolder(folder).first()

    suspend fun get(id: Long): ManagedFileEntity? = repository.getById(id)

    suspend fun getByRelativePath(relativePath: String): ManagedFileEntity? = repository.getByPath(relativePath)

    fun getFile(entity: ManagedFileEntity): File =
        File(context.filesDir, entity.relativePath)

    fun createChatFilesByContents(uris: List<Uri>): List<Uri> {
        val newUris = mutableListOf<Uri>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        uris.forEach { uri ->
            var partial: java.io.File? = null
            runCatching {
                val sourceName = getFileNameFromUri(uri) ?: uri.lastPathSegment ?: "file"
                val sourceMime = getFileMimeType(uri)
                val fileName = buildUuidFileName(displayName = sourceName, mimeType = sourceMime)
                // Opened before the copy is created: an unreadable source used to leave an empty
                // file behind in upload/.
                val inputStream = context.contentResolver.openInputStream(uri)
                    ?: error("Failed to open input stream for $uri")
                val file = dir.resolve(fileName)
                partial = file
                inputStream.use { input ->
                    file.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                val guessedMime = sourceMime ?: guessMimeType(file, sourceName)
                trackManagedFile(
                    folder = FileFolders.UPLOAD,
                    file = file,
                    displayName = sourceName,
                    mimeType = guessedMime
                )
                newUris.add(file.toUri())
            }.onFailure {
                // A copy cut short is not left half-written in upload/.
                partial?.delete()
                it.printStackTrace()
                Log.e(TAG, "createChatFilesByContents: Failed to save file from $uri", it)
                Logging.log(
                    TAG,
                    "createChatFilesByContents: Failed to save file from $uri ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
        return newUris
    }

    /**
     * Full-protocol round - [displayName]/[mimeType] are parameterized so callers that
     * save non-PNG payloads (e.g. the assist panel's JPEG screenshots) do not have to
     * mislabel them in the managed-file registry. Defaults keep the original PNG shape.
     */
    fun createChatFilesByByteArrays(
        byteArrays: List<ByteArray>,
        displayName: String = "image.png",
        mimeType: String = "image/png",
    ): List<Uri> {
        val newUris = mutableListOf<Uri>()
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        byteArrays.forEach { byteArray ->
            val fileName = buildUuidFileName(displayName = displayName, mimeType = mimeType)
            val file = dir.resolve(fileName)
            if (!file.exists()) {
                file.createNewFile()
            }
            val newUri = file.toUri()
            file.outputStream().use { outputStream ->
                outputStream.write(byteArray)
            }
            trackManagedFile(
                folder = FileFolders.UPLOAD,
                file = file,
                displayName = displayName,
                mimeType = mimeType
            )
            newUris.add(newUri)
        }
        return newUris
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun convertBase64ImagePartToLocalFile(message: UIMessage): UIMessage =
        withContext(Dispatchers.IO) {
            message.copy(
                parts = message.parts.map { part ->
                    when (part) {
                        is UIMessagePart.Image -> {
                            if (part.url.startsWith("data:image")) {
                                val sourceByteArray = Base64.decode(part.url.substringAfter("base64,").toByteArray())
                                val bitmap = BitmapFactory.decodeByteArray(sourceByteArray, 0, sourceByteArray.size)
                                val byteArray = FileUtils.compressBitmapToPng(bitmap)
                                val urls = createChatFilesByByteArrays(listOf(byteArray))
                                Log.i(
                                    TAG,
                                    "convertBase64ImagePartToLocalFile: convert base64 img to ${urls.joinToString(", ")}"
                                )
                                part.copy(
                                    url = urls.first().toString(),
                                )
                            } else {
                                part
                            }
                        }

                        else -> part
                    }
                }
            )
        }

    /**
     * Removes the files a deleted message or chat pointed at. They move to the chat trash first,
     * so an undo can put them back ([restoreChatFiles]); [purgeChatTrash] deletes them for good
     * once [CHAT_TRASH_RETENTION_MS] has passed. [immediate] (incognito) skips the trash.
     */
    fun deleteChatFiles(uris: List<Uri>, immediate: Boolean = false) {
        val relativePaths = mutableSetOf<String>()
        uris.filter { it.toString().startsWith("file:") }.forEach { uri ->
            val file = runCatching { uri.toFile() }
                .onFailure { Log.w(TAG, "deleteChatFiles: unusable file uri, kept: $uri", it) }
                .getOrNull() ?: return@forEach
            // Only the app's own chat folders. A message can point at the owner's originals
            // (show_image shows a gallery photo in place; Telegram inbox images live in
            // Downloads), and those must outlive the chat.
            val relative = FileUtils.chatOwnedRelativePath(context.filesDir, file) ?: return@forEach
            if (!file.exists()) return@forEach
            if (immediate || !moveToChatTrash(file, relative)) {
                file.delete()
                relativePaths.add(relative)
            }
        }
        appScope.launch(Dispatchers.IO) {
            relativePaths.forEach { path -> repository.deleteByPath(path) }
            if (!immediate) {
                kotlinx.coroutines.delay(CHAT_TRASH_RETENTION_MS + 1_000)
                purgeChatTrash()
            }
        }
    }

    private fun chatTrashFile(relative: String): File =
        File(File(context.filesDir, FileFolders.CHAT_TRASH), relative)

    private fun moveToChatTrash(file: File, relative: String): Boolean {
        val target = chatTrashFile(relative)
        target.parentFile?.mkdirs()
        if (target.exists()) target.delete()
        // Same volume, so a rename; the mtime marks when the undo window started.
        return file.renameTo(target).also { moved ->
            if (moved) target.setLastModified(System.currentTimeMillis())
        }
    }

    /** Undo: puts back every file [uris] point at that is still in the chat trash. */
    fun restoreChatFiles(uris: List<Uri>): Int {
        var restored = 0
        uris.filter { it.toString().startsWith("file:") }.forEach { uri ->
            val file = runCatching { uri.toFile() }
                .onFailure { Log.w(TAG, "restoreChatFiles: unusable file uri, not restored: $uri", it) }
                .getOrNull() ?: return@forEach
            val relative = FileUtils.chatOwnedRelativePath(context.filesDir, file) ?: return@forEach
            val trashed = chatTrashFile(relative)
            if (file.exists() || !trashed.exists()) return@forEach
            file.parentFile?.mkdirs()
            if (trashed.renameTo(file)) restored++
        }
        return restored
    }

    /** Deletes trashed chat files older than the retention window, with their file rows. */
    suspend fun purgeChatTrash(nowMs: Long = System.currentTimeMillis()): Int = withContext(Dispatchers.IO) {
        val root = File(context.filesDir, FileFolders.CHAT_TRASH)
        if (!root.exists()) return@withContext 0
        var purged = 0
        root.walkBottomUp().forEach { entry ->
            if (entry.isFile) {
                if (nowMs - entry.lastModified() < CHAT_TRASH_RETENTION_MS) return@forEach
                val relative = entry.relativeTo(root).path.replace(File.separatorChar, '/')
                if (entry.delete()) purged++
                // A file that came back through undo keeps its row.
                if (!File(context.filesDir, relative).exists()) repository.deleteByPath(relative)
            } else if (entry != root && entry.list().isNullOrEmpty()) {
                entry.delete()
            }
        }
        purged
    }

    suspend fun countChatFiles(): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            return@withContext Pair(0, 0)
        }
        val files = dir.listFiles() ?: return@withContext Pair(0, 0)
        val count = files.size
        val size = files.sumOf { it.length() }
        Pair(count, size)
    }

    fun createChatTextFile(text: String): UIMessagePart.Document {
        val dir = context.filesDir.resolve(FileFolders.UPLOAD)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        val fileName = buildUuidFileName(displayName = "pasted_text.txt", mimeType = "text/plain")
        val file = dir.resolve(fileName)
        file.writeText(text)
        trackManagedFile(
            folder = FileFolders.UPLOAD,
            file = file,
            displayName = "pasted_text.txt",
            mimeType = "text/plain"
        )
        return UIMessagePart.Document(
            url = file.toUri().toString(),
            fileName = "pasted_text.txt",
            mime = "text/plain"
        )
    }

    fun getImagesDir(): File {
        val dir = context.filesDir.resolve(FileFolders.IMAGES)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun getVideosDir(): File {
        val dir = context.filesDir.resolve(FileFolders.VIDEOS)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun createImageFileFromBase64(base64Data: String, filePath: String): File {
        val data = if (base64Data.startsWith("data:image")) {
            base64Data.substringAfter("base64,")
        } else {
            base64Data
        }

        val byteArray = Base64.decode(data.toByteArray())
        val file = File(filePath)
        file.parentFile?.mkdirs()
        file.writeBytes(byteArray)
        return file
    }

    fun listImageFiles(): List<File> {
        val imagesDir = getImagesDir()
        return imagesDir.listFiles()
            ?.filter { it.isFile && it.extension.lowercase() in listOf("png", "jpg", "jpeg", "webp") }
            ?.toList()
            ?: emptyList()
    }

    @OptIn(ExperimentalEncodingApi::class)
    suspend fun saveMessageImage(activityContext: Context, image: String) = withContext(Dispatchers.IO) {
        val activity = requireNotNull(activityContext.getActivity()) { "Activity not found" }
        when {
            image.startsWith("data:image") -> {
                val byteArray = Base64.decode(image.substringAfter("base64,").toByteArray())
                val bitmap = BitmapFactory.decodeByteArray(byteArray, 0, byteArray.size)
                activityContext.exportImage(activity, bitmap)
            }

            image.startsWith("file:") -> {
                val file = image.toUri().toFile()
                activityContext.exportImageFile(activity, file)
            }

            image.startsWith("/") -> {
                activityContext.exportImageFile(activity, File(image))
            }

            image.startsWith("http") -> {
                runCatching {
                    val url = URL(image)
                    val connection = url.openConnection() as HttpURLConnection
                    connection.connect()

                    if (connection.responseCode == HttpURLConnection.HTTP_OK) {
                        val bitmap = BitmapFactory.decodeStream(connection.inputStream)
                        activityContext.exportImage(activity, bitmap)
                    } else {
                        Log.e(
                            TAG,
                            "saveMessageImage: Failed to download image from $image, response code: ${connection.responseCode}"
                        )
                    }
                }.getOrNull()
            }

            else -> error("Invalid image format")
        }
    }

    suspend fun syncFolder(folder: String = FileFolders.UPLOAD): SyncResult = withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, folder)
        val diskFiles = if (dir.exists()) {
            dir.listFiles()?.filter { it.isFile }
                ?: return@withContext SyncResult(inserted = 0, removed = 0)
        } else {
            emptyList()
        }

        // 磁盘 -> 数据库：补录尚未登记的文件
        var inserted = 0
        val diskRelativePaths = HashSet<String>()
        diskFiles.forEach { file ->
            val relativePath = "${folder}/${file.name}"
            diskRelativePaths.add(relativePath)
            val existing = repository.getByPath(relativePath)
            if (existing == null) {
                val now = System.currentTimeMillis()
                val displayName = file.name
                val mimeType = guessMimeType(file, displayName)
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = file.lastModified().takeIf { it > 0 } ?: now,
                        updatedAt = now,
                    )
                )
                inserted += 1
            }
        }

        // 数据库 -> 磁盘：清理文件已不存在的孤儿记录
        var removed = 0
        repository.listByFolder(folder).first().forEach { entity ->
            if (entity.relativePath !in diskRelativePaths && !getFile(entity).isFile) {
                removed += repository.deleteByPath(entity.relativePath)
            }
        }

        SyncResult(inserted = inserted, removed = removed)
    }

    suspend fun delete(id: Long, deleteFromDisk: Boolean = true): Boolean = withContext(Dispatchers.IO) {
        val entity = repository.getById(id) ?: return@withContext false
        if (deleteFromDisk) {
            runCatching { getFile(entity).delete() }
        }
        repository.deleteById(id) > 0
    }

    /**
     * Files → Clean: every file in [folder] older than [cutoffMillis] (null: all of them), by its
     * file row or its date on disk, goes to the chat trash unless its name is in [inUse] (a chat,
     * an assistant or a teammate still shows it). A file changed in the last [CLEAN_SKIPS_FRESH_MS]
     * always stays: a fresh tool output or attachment may not be in any saved message yet. Its
     * row goes at once, so the Files list changes; [restoreCleaned] undoes it until
     * [purgeChatTrash] deletes the files for good.
     */
    suspend fun cleanUnused(
        folder: String,
        cutoffMillis: Long?,
        inUse: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): CleanResult = withContext(Dispatchers.IO) {
        fun old(time: Long) = cutoffMillis == null || time < cutoffMillis
        val dir = File(context.filesDir, folder)
        val rows = repository.listByFolder(folder).first()
        val rowByName = rows.associateBy { File(it.relativePath).name }
        val names = linkedSetOf<String>()
        rows.filter { old(it.createdAt) }.forEach { names += File(it.relativePath).name }
        dir.listFiles().orEmpty().filter { it.isFile && old(it.lastModified()) }.forEach { names += it.name }

        var kept = 0
        val doomed = mutableListOf<File>()
        names.forEach { name ->
            val file = File(dir, name)
            when {
                name in inUse -> kept++
                file.isFile && nowMs - file.lastModified() < CLEAN_SKIPS_FRESH_MS -> Unit
                file.isFile -> doomed += file
                // A row whose file is already gone.
                else -> rowByName[name]?.let { repository.deleteById(it.id) }
            }
        }
        val uris = doomed.map { it.toUri() }
        deleteChatFiles(uris)
        val trashedRows = doomed.filterNot { it.exists() }.mapNotNull { rowByName[it.name] }
        trashedRows.forEach { repository.deleteById(it.id) }
        CleanResult(removed = doomed.count { !it.exists() }, keptInUse = kept, trashedUris = uris, trashedRows = trashedRows)
    }

    /** Undo for [cleanUnused]: the files still in the chat trash go back, with their rows. */
    suspend fun restoreCleaned(result: CleanResult): Int = withContext(Dispatchers.IO) {
        val restored = restoreChatFiles(result.trashedUris)
        result.trashedRows.forEach { row ->
            if (getFile(row).isFile && repository.getByPath(row.relativePath) == null) repository.insert(row)
        }
        restored
    }

    /**
     * Deletes managed_files rows whose backing file no longer exists on disk (e.g. after a
     * backup restore replaced filesDir contents, or a manual delete outside the app).
     * Returns the number of rows pruned.
     *
     * Note: dangling references to spilled tool outputs live in the TEXT of
     * `message_node.messages` rows, not in managed_files - this prune deliberately does
     * not rewrite message history.
     */
    suspend fun pruneMissingFiles(): Int = withContext(Dispatchers.IO) {
        var pruned = 0
        for (folder in listOf(FileFolders.UPLOAD, FileFolders.SKILLS, FileFolders.FONTS, FileFolders.IMAGES, FileFolders.VIDEOS)) {
            repository.listByFolder(folder).first().forEach { entity ->
                if (!getFile(entity).exists()) {
                    pruned += repository.deleteById(entity.id)
                }
            }
        }
        pruned
    }

    private fun createTargetFile(folder: String, displayName: String, mimeType: String?): File {
        val dir = File(context.filesDir, folder)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, FileUtils.buildUuidFileName(displayName = displayName, mimeType = mimeType))
    }

    private fun buildUuidFileName(displayName: String?, mimeType: String?): String =
        FileUtils.buildUuidFileName(displayName, mimeType)

    private suspend fun createManagedFileEntity(
        folder: String,
        file: File,
        displayName: String,
        mimeType: String,
    ): ManagedFileEntity {
        val now = System.currentTimeMillis()
        return repository.insert(
            ManagedFileEntity(
                folder = folder,
                relativePath = buildRelativePath(folder, file),
                displayName = displayName,
                mimeType = mimeType,
                sizeBytes = file.length(),
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    private fun trackManagedFile(folder: String, file: File, displayName: String, mimeType: String) {
        val relativePath = buildRelativePath(folder, file)
        appScope.launch(Dispatchers.IO) {
            runCatching {
                val existing = repository.getByPath(relativePath)
                if (existing != null) {
                    return@runCatching
                }
                val now = System.currentTimeMillis()
                repository.insert(
                    ManagedFileEntity(
                        folder = folder,
                        relativePath = relativePath,
                        displayName = displayName,
                        mimeType = mimeType,
                        sizeBytes = file.length(),
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }.onFailure {
                Log.e(TAG, "trackManagedFile: Failed to track file ${file.absolutePath}", it)
                Logging.log(
                    TAG,
                    "trackManagedFile: Failed to track file ${file.absolutePath} ${it.message} | ${it.stackTraceToString()}"
                )
            }
        }
    }

    private fun buildRelativePath(folder: String, file: File): String =
        FileUtils.buildRelativePath(folder, file)

    fun getFileNameFromUri(uri: Uri): String? =
        FileUtils.getFileNameFromUri(context, uri)

    fun getFileMimeType(uri: Uri): String? =
        FileUtils.getFileMimeType(context, uri)

    private fun guessMimeType(file: File, fileName: String): String =
        FileUtils.guessMimeType(file, fileName)
}

data class SyncResult(
    val inserted: Int,
    val removed: Int,
)

/** What Files → Clean did: [removed] files went to the chat trash, [keptInUse] stayed because something uses them. */
data class CleanResult(
    val removed: Int,
    val keptInUse: Int,
    val trashedUris: List<Uri> = emptyList(),
    val trashedRows: List<ManagedFileEntity> = emptyList(),
)

object FileFolders {
        /**
         * Wire-up round - Linux workspace area root (`filesDir/workspaces`). Each workspace
         * holds `files/` (user files, bind-mounted as /workspace), `linux/` (the rootfs)
         * and `tmp/`. Backups include `files/` only; the rootfs is never archived.
         */
        const val WORKSPACES = "workspaces"

    const val UPLOAD = "upload"
    /** The agent's own home (`~`, see AgentWorkspace): its notes, learnings and drafts. */
    const val AGENT_HOME = "workspace"
    const val SKILLS = "skills"
    const val FONTS = "fonts"
    const val TOOL_OUTPUTS = "tool_outputs"
    /** Phase 4 - the decision journal and day episodes (JSON). */
    const val JOURNAL = "journal"
    const val IMAGES = "images"
    const val VIDEOS = "videos"
    /** Deleted chat files waiting out the undo window (never backed up, never chat-owned). */
    const val CHAT_TRASH = "chat-trash"
}

suspend fun FilesManager.saveUploadFromUri(
    uri: Uri,
    displayName: String? = null,
    mimeType: String? = null,
): ManagedFileEntity = saveManagedFromUri(
    folder = FileFolders.UPLOAD,
    uri = uri,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadFromBytes(
    bytes: ByteArray,
    displayName: String,
    mimeType: String = "application/octet-stream",
): ManagedFileEntity = saveManagedFromBytes(
    folder = FileFolders.UPLOAD,
    bytes = bytes,
    displayName = displayName,
    mimeType = mimeType,
)

suspend fun FilesManager.saveUploadText(
    text: String,
    displayName: String = "pasted_text.txt",
    mimeType: String = "text/plain",
): ManagedFileEntity = saveManagedText(
    folder = FileFolders.UPLOAD,
    text = text,
    displayName = displayName,
    mimeType = mimeType,
)
