package me.rerere.rikkahub.data.ai.tools.local

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.http.await
import me.rerere.common.net.withEgressGuard
import me.rerere.rikkahub.data.ai.net.EgressPolicy
import me.rerere.rikkahub.data.ai.tools.ToolEffect
import me.rerere.rikkahub.data.ai.tools.withEffect
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.buffer
import okio.sink
import java.io.File
import java.io.IOException
import java.net.InetAddress

/**
 * Why download_file refuses [url] before anything is fetched (a JSON envelope; null: it may go).
 * The same policy web_fetch follows ([egress], his My servers in a run he is present for, public
 * only otherwise): an http(s) URL whose host, a literal or every address the name resolves to, is
 * public or allowed. A name that doesn't resolve, or a non-http(s) URL, is refused. The download
 * itself goes through the guarded client, which checks every hop again (T3).
 */
internal fun downloadTargetRefusal(
    url: String,
    egress: EgressPolicy,
    resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
): String? {
    val trimmed = url.trim()
    val host = trimmed.takeIf { it.startsWith("http:", true) || it.startsWith("https:", true) }
        ?.toHttpUrlOrNull()?.host
        ?: return buildJsonObject {
            put("error", "bad_url")
            put("detail", "url must be an absolute http:// or https:// URL")
            put("recovery", "Pass the file's http(s) address.")
        }.toString()
    if (me.rerere.rikkahub.browser.isRenderTargetAllowed(trimmed, egress.startingAt(host), resolve)) return null
    return blockedAddress(host).toString()
}

internal fun blockedAddress(host: String): JsonObject = buildJsonObject {
    put("error", "blocked_address")
    put("detail", "blocked_private_address: $host (or it did not resolve)")
    put(
        "recovery",
        "Downloads refuse private, loopback and link-local addresses. Use a public URL, or ask the user to add " +
            "their server to Settings › Network › My servers (reachable only in a chat they are in, never in a job).",
    )
}

/** A file download_file wrote into his Downloads: its path when there is one, its uri, and the name it got. */
internal data class SavedDownload(val path: String?, val uri: String, val name: String)

fun downloadTool(
    context: Context,
    /** The private addresses this run may reach: his listed servers in a run he is present for (egressPolicyFor). */
    egress: EgressPolicy = EgressPolicy.PUBLIC_ONLY,
): Tool = downloadTool(egress) { url, name -> DownloadWorker.enqueue(context, url, name, egress.listed) }

/**
 * download_file checks the link ([downloadTargetRefusal]) and hands the download to
 * [DownloadWorker], so the turn goes on at once while the file comes in the background, as it did
 * with DownloadManager. [enqueue] starts the work for (url, file name) and returns its id.
 */
@VisibleForTesting
internal fun downloadTool(
    egress: EgressPolicy,
    resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    enqueue: (url: String, name: String) -> String,
): Tool = Tool(
    name = "download_file",
    description = """
        Download a file into the public Downloads folder. It runs in the background (at most 1 GB):
        the call answers at once with status "download started" and the file name, and a
        notification says when it finished or why it failed. Do not download the same file again
        while it runs; it lands in Downloads (a number is added when the name is taken).
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "The URL of the file to download")
                })
                put("filename", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional filename to save as (defaults to last URL path segment)")
                })
            },
            required = listOf("url")
        )
    },
    execute = {
        val params = it.jsonObject
        val url = params["url"]?.jsonPrimitive?.contentOrNull
            ?: error("url is required")
        val filenameParam = params["filename"]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotEmpty() }
        // His network only for his listed servers, while he is present.
        withContext(Dispatchers.IO) { downloadTargetRefusal(url, egress, resolve) }
            ?.let { refusal -> return@Tool listOf(UIMessagePart.Text(refusal)) }
        val target = url.trim().toHttpUrlOrNull()
            ?: return@Tool listOf(UIMessagePart.Text(buildJsonObject { put("error", "bad_url") }.toString()))
        val name = downloadName(filenameParam ?: target.pathSegments.lastOrNull { s -> s.isNotEmpty() })
        val id = enqueue(target.toString(), name)
        listOf(
            UIMessagePart.Text(
                buildJsonObject {
                    put("status", "download started")
                    put("filename", name)
                    put("download_id", id)
                    put("note", "It goes on in the background and lands in Downloads; a notification says when it is done. Do not download it again.")
                }.withEffect(ToolEffect.DISPATCHED).toString(),
            ),
        )
    }
)

/**
 * T3: fetches [url] through the guarded client ([egressGuard], which checks every redirect hop and
 * every name it resolves) into a temp file in [tempDir], at most [maxBytes], and only then
 * publishes it into his Downloads ([publish]). DownloadManager used to fetch it after a one-time
 * check of the first host: it followed redirects and resolved the name again with no guard, so a
 * public link could land his router's or a local service's page in Downloads. The outcome is the
 * envelope the notification and the work's output report.
 */
internal suspend fun fetchToDownloads(
    url: String,
    name: String,
    egress: EgressPolicy,
    client: OkHttpClient,
    tempDir: File,
    egressGuard: (OkHttpClient, EgressPolicy) -> OkHttpClient,
    publish: (File, String, String?) -> SavedDownload,
    maxBytes: Long = MAX_DOWNLOAD_BYTES,
): JsonObject = withContext(Dispatchers.IO) {
    val target = url.toHttpUrlOrNull() ?: return@withContext buildJsonObject { put("error", "bad_url") }
    tempDir.mkdirs()
    val temp = File.createTempFile("download-", ".part", tempDir)
    try {
        val guarded = egressGuard(client, egress.startingAt(target.host))
        guarded.newCall(Request.Builder().url(target).build()).await().use { response ->
            if (!response.isSuccessful) return@use downloadFailed(name, "HTTP ${response.code}")
            val bytes = copyWithin(response.body.source(), temp, maxBytes)
                ?: return@use downloadFailed(name, "larger than ${maxBytes / (1024 * 1024)} MB")
            val mime = response.body.contentType()?.let { type -> "${type.type}/${type.subtype}" }
            val saved = publish(temp, name, mime)
            buildJsonObject {
                put("status", "downloaded")
                if (saved.path != null) put("path", saved.path) else put("uri", saved.uri)
                put("filename", saved.name)
                if (saved.name != name) put("requested_filename", name)
                put("bytes", bytes)
            }.withEffect(if (saved.path != null) ToolEffect.VERIFIED else ToolEffect.DISPATCHED)
        }
    } catch (e: IOException) {
        // A hop (a redirect, a name resolved again) the guard refused.
        val reason = e.message.orEmpty()
        if (reason.startsWith("blocked_private_address")) blockedAddress(target.host) else downloadFailed(name, reason.ifBlank { e::class.java.simpleName })
    } finally {
        temp.delete()
    }
}

internal fun downloadFailed(name: String, reason: String): JsonObject = buildJsonObject {
    put("error", "download_failed")
    put("reason", reason)
    put("filename", name)
}.withEffect(ToolEffect.FAILED)

/** The name a download is saved under: the last part of what was asked, without a leading dot. */
internal fun downloadName(raw: String?): String =
    raw?.substringAfterLast('/')?.substringAfterLast('\\')?.trimStart('.')?.takeIf { it.isNotBlank() }
        ?: "download_${System.currentTimeMillis()}"

/**
 * Copies [source] into [target], at most [maxBytes]; null when there is more (the file is then
 * incomplete and the caller drops it).
 */
internal fun copyWithin(source: okio.BufferedSource, target: File, maxBytes: Long): Long? {
    var total = 0L
    target.sink().buffer().use { sink ->
        while (true) {
            val read = source.read(sink.buffer, DOWNLOAD_CHUNK)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            sink.emitCompleteSegments()
        }
    }
    return total
}

/**
 * Publishes [file] into the public Downloads folder as [name]. From Android 10 through MediaStore
 * (a pending row, the bytes, then the row made visible; MediaStore renames on a clash); before
 * that, a new file in the folder and a media scan.
 */
@Suppress("DEPRECATION") // The public folder's path names the file for read_file; MediaStore writes it from Android 10.
internal fun publishToDownloads(context: Context, file: File, name: String, mime: String?): SavedDownload {
    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            mime?.let { put(MediaStore.MediaColumns.MIME_TYPE, it) }
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Downloads refused $name")
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("no place to write $name")).use { out -> file.inputStream().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        val kept = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: name
        return SavedDownload(File(dir, kept).path, uri.toString(), kept)
    }
    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create ${dir.path}")
    val base = name.substringBeforeLast('.', name)
    val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
    var target = File(dir, name)
    var n = 1
    while (!target.createNewFile()) target = File(dir, "$base-${n++}$ext")
    file.copyTo(target, overwrite = true)
    MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mime), null)
    return SavedDownload(target.path, android.net.Uri.fromFile(target).toString(), target.name)
}

private const val DOWNLOAD_CHUNK = 64L * 1024
internal const val MAX_DOWNLOAD_BYTES = 1024L * 1024 * 1024
internal const val DOWNLOAD_CALL_TIMEOUT_MS = 10L * 60 * 1000

/** The guard every download goes through (DownloadWorker): each hop and name checked against the policy, the whole call bounded. */
internal val DOWNLOAD_EGRESS_GUARD: (OkHttpClient, EgressPolicy) -> OkHttpClient = { base, policy ->
    base.withEgressGuard(policy, callTimeoutMs = DOWNLOAD_CALL_TIMEOUT_MS)
}
