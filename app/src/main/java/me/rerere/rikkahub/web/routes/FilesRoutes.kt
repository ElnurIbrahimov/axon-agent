package me.rerere.rikkahub.web.routes

import android.content.Context
import androidx.core.net.toUri
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.readAvailable
import me.rerere.rikkahub.data.db.entity.ManagedFileEntity
import me.rerere.rikkahub.data.files.CredentialPaths
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FileUtils
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.saveUploadFromBytes
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.web.WebUploadOwners
import me.rerere.rikkahub.web.draftUploadDeletableWithoutPhone
import me.rerere.rikkahub.web.requireDeviceConfirmation
import me.rerere.rikkahub.web.dto.UploadFilesResponseDto
import me.rerere.rikkahub.web.dto.UploadedFileDto
import java.io.ByteArrayOutputStream
import java.io.File

private const val MAX_UPLOAD_FILE_SIZE_BYTES = 20 * 1024 * 1024 // 20 MB
// Aggregate caps: many sub-cap files in one request used to be unbounded.
private const val MAX_UPLOAD_PARTS = 32
private const val MAX_UPLOAD_TOTAL_BYTES = 64 * 1024 * 1024 // 64 MB across one request

fun Route.filesRoutes(
    filesManager: FilesManager,
    context: Context,
    /** W6 - which session uploaded which file. */
    uploadOwners: WebUploadOwners,
    /** The caller's web session, from its bearer token (null without one). */
    callerSessionId: suspend (ApplicationCall) -> String?,
    /** Every chat file name something still points at (the phone's Files -> Clean definition). */
    filesInUse: suspend () -> Set<String>,
) {
    route("/files") {
        // POST /api/files/upload - Upload files
        post("/upload") {
            val uploader = callerSessionId(call)
            val multipart = call.receiveMultipart()
            val uploadedFiles = mutableListOf<UploadedFileDto>()
            var partCount = 0
            var totalBytes = 0L

            while (true) {
                val part = multipart.readPart() ?: break
                partCount++
                // Bound both the number of parts and the aggregate body so
                // one request cannot fill device storage with many sub-cap files.
                if (partCount > MAX_UPLOAD_PARTS) {
                    throw BadRequestException("Too many parts: max $MAX_UPLOAD_PARTS")
                }
                try {
                    when (part) {
                        is PartData.FileItem -> {
                            val originalFileName = part.originalFileName
                                ?.takeIf { it.isNotBlank() }
                                ?: "file"
                            val displayName = sanitizeDisplayName(originalFileName)
                            val mimeType = part.contentType?.toString() ?: "application/octet-stream"
                            val bytes = readPartBytes(part, MAX_UPLOAD_FILE_SIZE_BYTES)
                            if (bytes.isEmpty()) {
                                throw BadRequestException("Uploaded file is empty")
                            }
                            totalBytes += bytes.size
                            if (totalBytes > MAX_UPLOAD_TOTAL_BYTES) {
                                throw BadRequestException(
                                    "Upload exceeds the total size cap (${MAX_UPLOAD_TOTAL_BYTES / (1024 * 1024)} MB)"
                                )
                            }

                            val entity = filesManager.saveUploadFromBytes(
                                bytes = bytes,
                                displayName = displayName,
                                mimeType = mimeType,
                            )
                            uploader?.let { uploadOwners.record(entity.id, it) }
                            uploadedFiles.add(entity.toUploadedFileDto(filesManager))
                        }

                        else -> {
                            // Ignore non-file fields.
                        }
                    }
                } finally {
                    part.dispose()
                }
            }

            if (uploadedFiles.isEmpty()) {
                throw BadRequestException("No files uploaded")
            }

            call.respond(
                status = HttpStatusCode.Created,
                message = UploadFilesResponseDto(files = uploadedFiles)
            )
        }

        // DELETE /api/files/{id} - Delete uploaded file
        delete("/{id}") {
            val idParam = call.pathParameters["id"]
                ?: throw BadRequestException("Missing file id")
            val id = idParam.toLongOrNull()
                ?: throw BadRequestException("Invalid file id")

            // W6: the composer's own fresh draft attachment, which no message uses, goes without a
            // tap (see draftUploadDeletableWithoutPhone).
            val ownDraft = filesManager.get(id)?.let { entity ->
                draftUploadDeletableWithoutPhone(
                    ownerSessionId = uploadOwners.ownerOf(id),
                    callerSessionId = callerSessionId(call),
                    createdAtMillis = entity.createdAt,
                    nowMillis = System.currentTimeMillis(),
                    referenced = { File(entity.relativePath).name in filesInUse() },
                )
            } == true
            if (!ownDraft) {
                // Destructive: the phone must confirm.
                if (!call.requireDeviceConfirmation(context, "Delete file", "file #$id")) return@delete
            }

            val deleted = filesManager.delete(id, deleteFromDisk = true)
            if (!deleted) {
                throw NotFoundException("File not found")
            }
            uploadOwners.forget(id)

            call.respond(HttpStatusCode.OK, mapOf("status" to "deleted"))
        }

        // GET /api/files/id/{id} - Get file by ID
        get("/id/{id}") {
            val idParam = call.pathParameters["id"]
                ?: throw BadRequestException("Missing file id")
            val id = idParam.toLongOrNull()
                ?: throw BadRequestException("Invalid file id")

            val entity = filesManager.get(id)
                ?: throw NotFoundException("File not found")

            // Same allowlist as the path route: a file row outside the served folders is a 404.
            val file = servedFile(context.filesDir, entity.relativePath)
                ?: throw NotFoundException("File not found")

            call.response.header("Content-Type", neutralizeScriptableContentType(entity.mimeType))
            call.respondFile(file)
        }

        // GET /api/files/path/{...} - Get file by relative path
        get("/path/{path...}") {
            val relativePath = call.pathParameters.getAll("path")?.joinToString("/")
                ?: throw BadRequestException("Missing file path")

            // Validate path to prevent directory traversal attacks
            if (relativePath.contains("..") || relativePath.startsWith("/")) {
                throw BadRequestException("Invalid file path")
            }

            // Only the files the web UI shows are served (see isServedFilesRoutePath); the
            // credential stores, logs, trash and workspace rootfs under filesDir never are.
            // 404 (not 400) so the response does not confirm the path exists.
            val file = servedFile(context.filesDir, relativePath)
                ?: throw NotFoundException("File not found")

            // Use managed file MIME type first because on-disk file names are UUID-only.
            val managedFileMime = filesManager.getByRelativePath(relativePath)?.mimeType
            val contentType = if (!managedFileMime.isNullOrBlank()) {
                managedFileMime
            } else {
                when (file.extension.lowercase()) {
                    "jpg", "jpeg" -> ContentType.Image.JPEG.toString()
                    "png" -> ContentType.Image.PNG.toString()
                    "gif" -> ContentType.Image.GIF.toString()
                    "webp" -> ContentType("image", "webp").toString()
                    "bmp" -> ContentType("image", "bmp").toString()
                    "svg" -> ContentType.Image.SVG.toString()
                    "pdf" -> ContentType.Application.Pdf.toString()
                    "json" -> ContentType.Application.Json.toString()
                    "txt", "log", "conf", "config", "diff", "patch" -> ContentType.Text.Plain.toString()
                    "md" -> ContentType("text", "markdown").toString()
                    "html", "htm" -> ContentType.Text.Html.toString()
                    "css" -> ContentType.Text.CSS.toString()
                    "xml" -> ContentType.Text.Xml.toString()
                    "csv" -> ContentType.Text.CSV.toString()
                    "yml", "yaml" -> ContentType("text", "yaml").toString()
                    "ini", "toml", "env" -> ContentType.Text.Plain.toString()
                    "go", "py", "rs", "java", "kt", "c", "cpp", "h", "cs", "rb", "php",
                    "swift", "dart", "scala", "sh", "bash", "zsh", "js", "ts", "tsx",
                    "jsx", "vue", "scss", "less", "sql", "graphql", "proto" -> ContentType.Text.Plain.toString()
                    "mp4" -> ContentType("video", "mp4").toString()
                    "webm" -> ContentType("video", "webm").toString()
                    "mp3" -> ContentType.Audio.MPEG.toString()
                    "wav" -> ContentType("audio", "wav").toString()
                    "ogg" -> ContentType("audio", "ogg").toString()
                    else -> ContentType.Application.OctetStream.toString()
                }
            }

            call.response.header("Content-Type", neutralizeScriptableContentType(contentType))
            call.respondFile(file)
        }
    }
}

// GET /api/assets/{...} - Get file from app assets
fun Route.assetsRoutes(context: Context) {
    route("/assets") {
        get("/{path...}") {
            val relativePath = call.pathParameters.getAll("path")?.joinToString("/")
                ?: throw BadRequestException("Missing asset path")

            if (relativePath.contains("..") || relativePath.startsWith("/")) {
                throw BadRequestException("Invalid asset path")
            }

            val contentType = when (relativePath.substringAfterLast('.').lowercase()) {
                "jpg", "jpeg" -> ContentType.Image.JPEG
                "png" -> ContentType.Image.PNG
                "gif" -> ContentType.Image.GIF
                "webp" -> ContentType("image", "webp")
                "svg" -> ContentType.Image.SVG
                "json" -> ContentType.Application.Json
                "html" -> ContentType.Text.Html
                "txt" -> ContentType.Text.Plain
                else -> ContentType.Application.OctetStream
            }

            try {
                val inputStream = context.assets.open(relativePath)
                call.response.header("Content-Type", contentType.toString())
                call.respondOutputStream {
                    inputStream.use { it.copyTo(this) }
                }
            } catch (_: Exception) {
                throw NotFoundException("Asset not found: $relativePath")
            }
        }
    }
}

private suspend fun readPartBytes(part: PartData.FileItem, maxBytes: Int): ByteArray {
    val input = part.provider()
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var totalBytes = 0

    while (true) {
        val read = input.readAvailable(buffer, 0, buffer.size)
        if (read <= 0) break

        totalBytes += read
        if (totalBytes > maxBytes) {
            throw BadRequestException("File too large: max ${maxBytes / (1024 * 1024)} MB")
        }

        output.write(buffer, 0, read)
    }

    return output.toByteArray()
}

private fun sanitizeDisplayName(fileName: String): String {
    val normalized = fileName.substringAfterLast('/').substringAfterLast('\\')
    return normalized
        .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
        .ifBlank { "file" }
}

private fun ManagedFileEntity.toUploadedFileDto(filesManager: FilesManager) = UploadedFileDto(
    id = id,
    url = filesManager.getFile(this).toUri().toString(),
    fileName = displayName,
    mime = mimeType,
    size = sizeBytes,
)

/**
 * Credential paths under filesDir that the file server must never expose.
 * The list lives in the shared [CredentialPaths] (one source of truth for this route AND
 * the agent's file tools): it also covers `web_auth_salt`, `browser-profile/` (WebView
 * cookies), `known_hosts`, `mcp/`, `cost/` and `model_metadata.json`. This route serves
 * far less than "not denied": see [isServedFilesRoutePath].
 */
internal fun isDeniedFilesRoutePath(relativePath: String): Boolean =
    CredentialPaths.isDeniedRelativePath(relativePath)

/** Folders whose every file the web UI may show: attachments, avatars, audio, made pictures, videos. */
private val SERVED_FILES_ROUTE_FOLDERS = setOf(FileFolders.UPLOAD, FileFolders.IMAGES, FileFolders.VIDEOS)

/** The picture types show_image displays: the only files served from the agent home and workspace files. */
private val SERVED_PICTURE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")

/** A workspace's user files sit in `workspaces/<root>/files/`; its `linux/` rootfs and `tmp/` are never served. */
private const val WORKSPACE_USER_FILES = "files"

/**
 * True when GET /files/path or GET /files/id may serve this filesDir-relative path. An allowlist,
 * so a new internal folder stays private by default: every file under `upload/`, `images/` and
 * `videos/`, plus pictures (png, jpg, jpeg, webp, gif, bmp) under the agent home `workspace/`
 * and a workspace's `workspaces/<root>/files/`, where show_image finds them. A path the
 * credential deny-list refuses is never served, even inside those folders. Backslashes,
 * empty, `.` and `..` segments are refused outright.
 */
internal fun isServedFilesRoutePath(relativePath: String): Boolean {
    if ('\\' in relativePath) return false
    val segments = relativePath.split('/')
    if (segments.size < 2 || segments.any { it.isEmpty() || it == "." || it == ".." }) return false
    if (isDeniedFilesRoutePath(relativePath)) return false
    val folder = segments.first()
    if (folder in SERVED_FILES_ROUTE_FOLDERS) return true
    val isPicture = segments.last().substringAfterLast('.', "").lowercase() in SERVED_PICTURE_EXTENSIONS
    if (!isPicture) return false
    return when (folder) {
        FileFolders.AGENT_HOME -> true
        FileFolders.WORKSPACES -> segments.size >= 4 && segments[2] == WORKSPACE_USER_FILES
        else -> false
    }
}

/**
 * The file the files routes may send for [relativePath], or null (the caller answers 404).
 * Both the path as asked and the path it really resolves to (canonical, links followed) must
 * pass [isServedFilesRoutePath]: a link inside a served folder that points at the datastore,
 * the journal or anywhere outside filesDir is refused. The returned file is the resolved one.
 */
internal fun servedFile(filesDir: File, relativePath: String): File? {
    if (!isServedFilesRoutePath(relativePath)) return null
    val resolved = FileUtils.getRelativePathInFilesDir(filesDir, File(filesDir, relativePath)) ?: return null
    if (!isServedFilesRoutePath(resolved)) return null
    return File(filesDir, resolved).takeIf { it.isFile }
}

private val SCRIPTABLE_MIME_TYPES = setOf(
    "text/html",
    "application/xhtml+xml",
    "image/svg+xml",
    "text/xml",
    "application/xml",
    "text/javascript",
    "application/javascript",
    "text/ecmascript",
    "application/ecmascript",
)

/**
 * Scriptable content types are neutralized on the same-origin file routes. Serving
 * `text/html` / `image/svg+xml` from the API origin lets an uploaded file execute script in
 * the app's own origin (reach localStorage + the API with the session cookie).
 */
internal fun neutralizeScriptableContentType(contentType: String): String {
    val mime = contentType.substringBefore(';').trim().lowercase()
    return if (mime in SCRIPTABLE_MIME_TYPES) "text/plain; charset=utf-8" else contentType
}
