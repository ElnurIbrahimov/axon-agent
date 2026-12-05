package me.rerere.rikkahub.data.ai.tools.local

import android.app.DownloadManager
import android.content.Context
import android.os.Environment
import androidx.core.net.toUri
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.net.EgressPolicy
import me.rerere.rikkahub.data.ai.tools.ToolEffect
import me.rerere.rikkahub.data.ai.tools.logReadbackFailure
import me.rerere.rikkahub.data.ai.tools.withEffect

/**
 * Why download_file refuses [url] before DownloadManager sees it (a JSON envelope; null: it may go).
 * The same policy web_fetch follows ([egress], his My servers in a run he is present for, public
 * only otherwise): an http(s) URL whose host, a literal or every address the name resolves to, is
 * public or allowed. A name that doesn't resolve, or a non-http(s) URL, is refused. DownloadManager
 * resolves the name again and follows redirects itself, so this is a pre-flight (the same window
 * the headless browser's check has), not a guard on every hop.
 */
internal fun downloadTargetRefusal(
    url: String,
    egress: EgressPolicy,
    resolve: (String) -> List<java.net.InetAddress> = { java.net.InetAddress.getAllByName(it).toList() },
): String? {
    val trimmed = url.trim()
    val host = trimmed.takeIf { it.startsWith("http:", true) || it.startsWith("https:", true) }
        ?.let { with(okhttp3.HttpUrl.Companion) { it.toHttpUrlOrNull() } }?.host
        ?: return buildJsonObject {
            put("error", "bad_url")
            put("detail", "url must be an absolute http:// or https:// URL")
            put("recovery", "Pass the file's http(s) address.")
        }.toString()
    if (me.rerere.rikkahub.browser.isRenderTargetAllowed(trimmed, egress.startingAt(host), resolve)) return null
    return buildJsonObject {
        put("error", "blocked_address")
        put("detail", "blocked_private_address: $host (or it did not resolve)")
        put(
            "recovery",
            "Downloads refuse private, loopback and link-local addresses. Use a public URL, or ask the user to add " +
                "their server to Settings › Network › My servers (reachable only in a chat they are in, never in a job).",
        )
    }.toString()
}

fun downloadTool(
    context: Context,
    /** The private addresses this run may reach: his listed servers in a run he is present for (egressPolicyFor). */
    egress: EgressPolicy = EgressPolicy.PUBLIC_ONLY,
): Tool = Tool(
    name = "download_file",
    description = """
        Download a file via Android's DownloadManager into the public Downloads directory. Waits up
        to 20 seconds: a finished download returns its real path and filename (Android adds "-1"
        when the name is taken), or its uri instead of a path when Android saved it to a content://
        location, a failed one returns download_failed with the reason (HTTP 404,
        not enough space), and a longer one returns status "still downloading" with the bytes so
        far while it goes on in the background.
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
        // His network only for his listed servers, while he is present; checked before
        // DownloadManager, which would reach any address.
        downloadTargetRefusal(url, egress)?.let { refusal -> return@Tool listOf(UIMessagePart.Text(refusal)) }

        try {
            val uri = url.toUri()
            val rawName = filenameParam
                ?: uri.lastPathSegment
                ?: "download_${System.currentTimeMillis()}"
            val name = rawName.substringAfterLast('/').trimStart('.').ifEmpty {
                "download_${System.currentTimeMillis()}"
            }
            val request = DownloadManager.Request(uri)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                .setAllowedOverMetered(true)
                .setAllowedOverRoaming(true)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                .setTitle(name)
            val dm = context.getSystemService(DownloadManager::class.java)
                ?: return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject { put("error", "DownloadManager unavailable") }.toString()
                    )
                )
            val id = dm.enqueue(request)
            listOf(UIMessagePart.Text(downloadOutcome(id, name, awaitDownload(dm, id)).toString()))
        } catch (e: IllegalArgumentException) {
            listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", e.message ?: "invalid argument") }.toString()
                )
            )
        } catch (e: SecurityException) {
            listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", e.message ?: "security error") }.toString()
                )
            )
        }
    }
)

/** What DownloadManager's row for a download said when it was read. */
internal data class DownloadSnapshot(
    /** DownloadManager.STATUS_*. */
    val status: Int,
    /** COLUMN_REASON: the HTTP code or an ERROR_* for a failed one. */
    val reason: Int,
    /** COLUMN_LOCAL_URI, a file:// URI once the file exists. */
    val localUri: String?,
    val bytesSoFar: Long,
    /** -1 while the size is not known. */
    val totalBytes: Long,
)

/**
 * The tool's answer from the download's row: the file really written (Android saves
 * "report-1.pdf" when "report.pdf" exists) once it finished, why it failed, or that it is still
 * going with the bytes so far. [snap] null: the row could not be read.
 */
internal fun downloadOutcome(id: Long, requestedName: String, snap: DownloadSnapshot?): JsonObject = when (snap?.status) {
    DownloadManager.STATUS_SUCCESSFUL -> {
        val path = snap.localUri?.let(::fileUriPath)
        val name = path?.substringAfterLast('/')?.takeIf { it.isNotEmpty() } ?: requestedName
        buildJsonObject {
            put("download_id", id)
            put("status", "downloaded")
            if (path != null) put("path", path) else snap.localUri?.let { put("uri", it) }
            put("filename", name)
            if (name != requestedName) put("requested_filename", requestedName)
            if (snap.bytesSoFar > 0) put("bytes", snap.bytesSoFar)
        }.withEffect(if (path != null) ToolEffect.VERIFIED else ToolEffect.DISPATCHED)
    }
    DownloadManager.STATUS_FAILED -> buildJsonObject {
        put("error", "download_failed")
        put("reason", downloadFailureReason(snap.reason))
        put("download_id", id)
        put("filename", requestedName)
    }.withEffect(ToolEffect.FAILED)
    else -> buildJsonObject {
        put("download_id", id)
        put("filename", requestedName)
        if (snap == null) {
            put("status", "queued")
            put("note", "Its progress could not be read; look in Downloads before downloading it again.")
        } else {
            put("status", "still downloading")
            put("bytes_so_far", snap.bytesSoFar)
            if (snap.totalBytes > 0) put("total_bytes", snap.totalBytes)
            put("note", "It goes on in the background and lands in Downloads; do not download it again.")
        }
    }.withEffect(ToolEffect.DISPATCHED)
}

private fun downloadFailureReason(reason: Int): String = when {
    reason in 100..599 -> "HTTP $reason"
    reason == DownloadManager.ERROR_INSUFFICIENT_SPACE -> "not enough space"
    else -> "code $reason"
}

/**
 * The path of a file:// URI, percent-escapes decoded ("my%20report.pdf" is "my report.pdf"); null
 * for any other scheme (a content:// location has no path to report as written).
 */
private fun fileUriPath(uri: String): String? {
    if (!uri.startsWith("file:", ignoreCase = true)) return null
    return runCatching { java.net.URI(uri).path }.onFailure { logReadbackFailure(it) }.getOrNull()
        ?: uri.removePrefix("file://")
}

private const val DOWNLOAD_POLL_MS = 500L
private const val DOWNLOAD_POLLS = 40 // 20 s

/** Reads the download's row every half second until it finished or failed, for up to 20 s. */
private suspend fun awaitDownload(dm: DownloadManager, id: Long): DownloadSnapshot? {
    var last: DownloadSnapshot? = null
    for (attempt in 0..DOWNLOAD_POLLS) {
        last = runCatching { queryDownload(dm, id) }.onFailure { logReadbackFailure(it) }.getOrNull()
        val done = last == null || last.status == DownloadManager.STATUS_SUCCESSFUL || last.status == DownloadManager.STATUS_FAILED
        if (done) return last
        if (attempt < DOWNLOAD_POLLS) delay(DOWNLOAD_POLL_MS)
    }
    return last
}

private fun queryDownload(dm: DownloadManager, id: Long): DownloadSnapshot? =
    dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
        if (!c.moveToFirst()) return@use null
        DownloadSnapshot(
            status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
            reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)),
            localUri = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI)),
            bytesSoFar = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)),
            totalBytes = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)),
        )
    }
