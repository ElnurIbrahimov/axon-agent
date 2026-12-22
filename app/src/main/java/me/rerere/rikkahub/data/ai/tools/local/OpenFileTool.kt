package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffectField
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import java.io.File

/**
 * `open_file` — fire ACTION_VIEW to open a file in the user's preferred OS viewer
 * (Gallery, PDF reader, audio player, text editor, etc.). The user lands on the
 * file in the destination app and can read / edit / share from there.
 *
 * Every file goes through FileProvider, so the destination app gets a content:// URI it can
 * read across the sandbox boundary. A file:// URI handed to another app is refused by Android
 * 7+ (FileUriExposedException), which used to fail every /sdcard file. A removable SD card is
 * not shared: those files need a content:// URI from the file picker.
 *
 * Approval-gated (in [me.rerere.rikkahub.data.ai.tools.ToolApprovalDefaults.ALWAYS_ASK])
 * because launching arbitrary apps on a user-supplied path is a privilege surface —
 * same reasoning as `launch_app`.
 */
fun openFileTool(
    context: Context,
    invocationContext: ToolInvocationContext = ToolInvocationContext.EMPTY,
    streamer: InteractiveToolStreamer = InteractiveToolStreamer.NoOp,
): Tool = Tool(
    name = "open_file",
    description = "Open a file in the user's OS viewer (Gallery / PDF reader / audio player / text editor). Backgrounds the app; user reads/edits in the destination app. Path accepts ~, an absolute file path, or a content:// URI (USB / SD / Downloads / cloud / shared media). Optional mime_type forces a specific viewer when the extension is ambiguous.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject {
                    put("type", "string")
                    put("description", "Absolute path or ~/... to the file")
                })
                put("mime_type", buildJsonObject {
                    put("type", "string")
                    put("description", "Optional override — defaults to the OS guess from the file extension")
                })
            },
            required = listOf("path"),
        )
    },
    execute = { input ->
        wakeScreenIfNeeded(context)
        val params = input.jsonObject
        val rawPath = params["path"]?.jsonPrimitive?.contentOrNull
        if (rawPath.isNullOrBlank()) {
            return@Tool listOf(UIMessagePart.Text(
                buildJsonObject { put("error", "missing_path"); put("detail", "path is required") }.toString()
            ))
        }
        val mimeOverrideEarly = params["mime_type"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

        // content:// URI — fire ACTION_VIEW directly on the URI (no FileProvider needed;
        // the DocumentsProvider already exposes a readable content:// URI).
        if (ContentUriSafetyGuard.isContentUri(rawPath)) {
            (ContentUriSafetyGuard.check(rawPath)
                ?: ContentUriSafetyGuard.checkOwnProvider(rawPath, ContentUriSafetyGuard.OWN_FILE_PROVIDER_AUTHORITY, write = false))?.let { v ->
                return@Tool listOf(UIMessagePart.Text(fmErrEnvelope(v.code, v.detail)))
            }
            val uri = android.net.Uri.parse(rawPath)
            val mime = mimeOverrideEarly
                ?: context.contentResolver.getType(uri)
                ?: "*/*"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching {
                context.startActivity(intent)
            }.onFailure {
                return@Tool listOf(UIMessagePart.Text(fmErrEnvelope(
                    "no_handler",
                    "No installed app can open content of type '$mime': ${it.message ?: it::class.simpleName}",
                )))
            }
            val result = listOf(UIMessagePart.Text(buildJsonObject {
                put("path", rawPath)
                put("mime", mime)
            // An external viewer was handed the file; whether it rendered
            // anything is not observable from here. DISPATCHED is the ceiling.
            }.withEffectField(me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED).toString()))
            streamer.streamIfHeadless(invocationContext, "OpenFile: content URI")
            return@Tool result
        }

        val path = AgentWorkspace.expand(rawPath)
        PathSafetyGuard.check(path)?.let { v ->
            return@Tool listOf(UIMessagePart.Text(fmErrEnvelope(v.code, v.detail)))
        }
        val file = File(path)
        if (!file.exists() || !file.isFile) {
            return@Tool listOf(UIMessagePart.Text(fmErrEnvelope("not_found", "File not found: $rawPath")))
        }
        val mimeOverride = params["mime_type"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val mime = mimeOverride
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
            ?: "*/*"

        val absolute = file.absolutePath
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrElse {
            return@Tool listOf(UIMessagePart.Text(fmErrEnvelope(
                "not_shareable",
                "This file cannot be handed to another app by path (files on a removable SD card are not shared). " +
                    "Open it with a content:// URI from the file picker instead.",
            )))
        }

        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            return@Tool listOf(UIMessagePart.Text(fmErrEnvelope(
                "no_handler",
                "No installed app can open files of type '$mime': ${it.message ?: it::class.simpleName}",
            )))
        }
        val result = listOf(UIMessagePart.Text(buildJsonObject {
            put("path", absolute)
            put("mime", mime)
        // Same ceiling on the file-URI path: the viewer was launched, its
        // rendering is not observable here.
        }.withEffectField(me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED).toString()))
        streamer.streamIfHeadless(invocationContext, "OpenFile: ${absolute.substringAfterLast('/')}")
        result
    },
)
