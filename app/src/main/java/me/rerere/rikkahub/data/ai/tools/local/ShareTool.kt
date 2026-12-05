package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffectField
import android.content.Context
import android.content.Intent
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.documents.ShareablePaths

fun shareTool(
    context: Context,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
    /** The folders a shared file may come from (tests use their own). */
    roots: () -> ShareablePaths.Roots = { ShareablePaths.roots(context.filesDir) },
    /** The content:// URI another app reads the file through (the app's FileProvider). */
    uriFor: (java.io.File) -> android.net.Uri = { file ->
        androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    },
): Tool = Tool(
    name = "share",
    description = """
        Open the system share sheet so the user can send text, a URL or a file to another app
        (messages, email, etc.). Give text, url or path. path is a file's full path in
        Documents/Axon (what make_document, make_slides and make_spreadsheet save), this app's
        chat files, or a workspace's files folder (its phone path is in the workspace notes);
        it is sent as the file itself with its real type.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "Text content to share")
                })
                put("url", buildJsonObject {
                    put("type", "string")
                    put("description", "URL to share")
                })
                put("subject", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional subject (e.g., for email)")
                })
                put("path", buildJsonObject {
                    put("type", "string")
                    put("description", "Full path of a file to share, e.g. /storage/emulated/0/Documents/Axon/Report.pdf")
                })
            }
        )
    },
    execute = {
        wakeScreenIfNeeded(context)
        val params = it.jsonObject
        val text = params["text"]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotEmpty() }
        val url = params["url"]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotEmpty() }
        val subject = params["subject"]?.jsonPrimitive?.contentOrNull
        val path = params["path"]?.jsonPrimitive?.contentOrNull?.takeIf { s -> s.isNotBlank() }

        if (path != null) {
            val result = shareFile(context, path, text, subject, roots(), uriFor)
            streamer.streamIfHeadless(invocationContext, "Share: ${path.substringAfterLast('/')}")
            return@Tool listOf(UIMessagePart.Text(result))
        }

        if (text == null && url == null) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "provide at least one of text or url (or a file path)") }.toString()
                )
            )
        }

        val combined = listOfNotNull(text, url).joinToString("\n")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, combined)
            if (!subject.isNullOrEmpty()) {
                putExtra(Intent.EXTRA_SUBJECT, subject)
            }
        }
        val chooser = Intent.createChooser(intent, null)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)

        // The chooser is the Android share sheet: the user picks a target,
        // and whether anything was shared is not observable from here. DISPATCHED is the ceiling.
        val payload = buildJsonObject { }
            .withEffectField(me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED)
        val shareLabel = combined.take(50)
        streamer.streamIfHeadless(invocationContext, "Share: $shareLabel")
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

/**
 * Sends a file through the share sheet: only from [roots], through the FileProvider, as
 * EXTRA_STREAM with its real MIME type and a read grant for the app he picks.
 */
/**
 * A private copy of [file] for the share sheet, in the cache folder the app's FileProvider serves,
 * under the file's own name; copies older than a day are dropped first.
 */
internal fun stageShareCopy(cacheDir: java.io.File, file: java.io.File): java.io.File {
    val base = java.io.File(cacheDir, "share-staging")
    val dayAgo = System.currentTimeMillis() - 24L * 60 * 60 * 1000
    base.listFiles().orEmpty().filter { it.lastModified() < dayAgo }.forEach { it.deleteRecursively() }
    val dir = java.io.File(base, java.util.UUID.randomUUID().toString()).apply { mkdirs() }
    return file.copyTo(java.io.File(dir, file.name))
}

private fun shareFile(
    context: Context,
    path: String,
    text: String?,
    subject: String?,
    roots: ShareablePaths.Roots,
    uriFor: (java.io.File) -> android.net.Uri,
): String {
    val allowed = when (val r = ShareablePaths.resolve(path, roots)) {
        is ShareablePaths.Resolution.Refused -> return buildJsonObject {
            put("error", "path_not_shareable")
            put("detail", r.reason)
        }.toString()
        is ShareablePaths.Resolution.Allowed -> r
    }
    // Z1-B minor: the file checked is copied now, and the copy is what the other app reads: a link
    // swapped in before he picks where to send it changes nothing.
    val staged = try {
        stageShareCopy(context.cacheDir, allowed.file)
    } catch (e: java.io.IOException) {
        android.util.Log.w("ShareTool", "could not stage a copy to share", e)
        return buildJsonObject {
            put("error", "path_not_shareable")
            put("detail", "the file could not be read")
        }.toString()
    }
    val uri = try {
        uriFor(staged)
    } catch (e: IllegalArgumentException) {
        android.util.Log.w("ShareTool", "no FileProvider root for a shareable file", e)
        return buildJsonObject {
            put("error", "path_not_shareable")
            put("detail", "this file cannot be handed to another app")
        }.toString()
    }
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = allowed.mime
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = android.content.ClipData.newRawUri(allowed.file.name, uri)
        if (!text.isNullOrEmpty()) putExtra(Intent.EXTRA_TEXT, text)
        if (!subject.isNullOrEmpty()) putExtra(Intent.EXTRA_SUBJECT, subject)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    // Whether he sends it is not observable from here: DISPATCHED is the ceiling.
    return buildJsonObject {
        put("shared", allowed.file.name)
        put("mime", allowed.mime)
    }.withEffectField(me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED).toString()
}
