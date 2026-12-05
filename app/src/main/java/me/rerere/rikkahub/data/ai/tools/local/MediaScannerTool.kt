package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffect
import android.content.Context
import android.media.MediaScannerConnection
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

fun mediaScannerTool(context: Context): Tool = Tool(
    name = "scan_media",
    description = """
        Notify Android's media scanner about file paths so they appear in gallery / music apps.
        Use after creating media files so they show up to other apps. On Android 10+ scoped
        storage may ignore paths your app cannot directly access; for newly created media,
        prefer writing through MediaStore when available.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("paths", buildJsonObject {
                    put("type", "array")
                    put("description", "List of absolute file paths to scan")
                    put("items", buildJsonObject { put("type", "string") })
                })
            },
            required = listOf("paths")
        )
    },
    execute = {
        val params = it.jsonObject
        val pathsArray: JsonArray = (params["paths"] as? JsonArray)
            ?: params["paths"]?.jsonArray
            ?: error("paths is required")
        val paths = pathsArray.mapNotNull { entry -> entry.jsonPrimitive.contentOrNull }
            .filter { p -> p.isNotEmpty() }

        if (paths.isEmpty()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject { put("error", "paths must not be empty") }.toString()
                )
            )
        }

        // scanFile is asynchronous and returns nothing; `scanned` used to be
        // the number of paths we ASKED for. The completion listener reports a uri per file, and a
        // null uri means the media database refused it. Wait for the callbacks (bounded) and report
        // what was actually indexed.
        val indexed = java.util.concurrent.atomic.AtomicInteger(0)
        val done = java.util.concurrent.CountDownLatch(1)
        var remaining = paths.size
        val lock = Any()
        try {
            MediaScannerConnection.scanFile(
                context,
                paths.toTypedArray(),
                null,
            ) { _: String?, uri: android.net.Uri? ->
                if (uri != null) indexed.incrementAndGet()
                synchronized(lock) {
                    remaining--
                    if (remaining <= 0) done.countDown()
                }
            }
        } catch (e: Throwable) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("error", "scan_failed: ${e.message ?: e::class.simpleName}")
                    }.toString()
                )
            )
        }
        val settled = done.await(SCAN_SETTLE_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        val hit = indexed.get()
        val payload = buildJsonObject {
            put("scanned", paths.size)
            put("indexed", hit)
        }.withEffect(
            when {
                !settled -> me.rerere.rikkahub.data.ai.tools.ToolEffect.UNKNOWN
                hit > 0 -> me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                else -> me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
            },
        )
        listOf(UIMessagePart.Text(payload.toString()))
    }
)

/** How long scan_media waits for the media scanner callbacks. */
private const val SCAN_SETTLE_MS = 5_000L
