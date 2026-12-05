package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.data.ai.tools.withEffect
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.delay
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.service.ActionLogEntry
import me.rerere.rikkahub.service.RikkaAccessibilityService
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val SCREENSHOT_CACHE_DIR = "screenshots"
private const val PICTURES_SUBDIR = "Axon/Screenshots"
private const val PRUNE_OLDER_THAN_MS = 60L * 60L * 1000L  // 1 hour — cache only

private const val SCREENSHOT_JPEG_QUALITY = 85

private fun pruneOldCacheScreenshots(dir: File) {
    val cutoff = System.currentTimeMillis() - PRUNE_OLDER_THAN_MS
    dir.listFiles()?.forEach { f ->
        if (f.lastModified() < cutoff) f.delete()
    }
}

fun takeScreenshotTool(context: Context): Tool = Tool(
    name = "take_screenshot",
    description = "Capture the current display via AccessibilityService and return it as a vision attachment. Kept private in the app's cache; pass save_to_gallery=true only when the owner asks to keep the screenshot (it then also goes to Pictures/Axon/Screenshots/ and gallery_path is its on-device path). Secure surfaces (banking, DRM, password fields) error gracefully. OS-rate-limited to ~1/sec; a capture refused for that is retried once a second later. The result includes screen_state (foreground package, shade_open, display size). For \"did my action work\" checks prefer the \"after\" object that action tools already return; screenshot only when you need visual detail.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("display_id", buildJsonObject {
                    put("type", "integer")
                    put("description", "Display id to capture (default 0)")
                })
                put("save_to_gallery", buildJsonObject {
                    put("type", "boolean")
                    put("description", "Also save a copy to the phone's Gallery (default false). Only when the owner asked to keep it.")
                })
            }
        )
    },
    execute = { input ->
        val displayId = input.jsonObject["display_id"]?.jsonPrimitive?.intOrNull ?: 0
        // F9 - every agent screenshot used to land in the Gallery, so private screens (chats,
        // banking) ended up in the owner's photo backup. The model gets the cache copy either way.
        val keep = input.jsonObject["save_to_gallery"]?.jsonPrimitive?.booleanOrNull == true

        val outcome = AccessibilityServiceHandle.withService { svc ->
            val cacheDir = File(context.cacheDir, SCREENSHOT_CACHE_DIR).apply { mkdirs() }
            pruneOldCacheScreenshots(cacheDir)
            // P9b - the tap ring must not end up in what the model sees.
            me.rerere.rikkahub.service.FingerRing.hideAll(svc)
            val res = captureWithRateLimitRetry({ svc.captureScreenshot(displayId) })
            when (res) {
                is RikkaAccessibilityService.ScreenshotOutcome.Failure -> {
                    svc.appendLog(
                        ActionLogEntry(
                            type = "take_screenshot",
                            paramsSummary = "fail:${res.reason}",
                            success = false,
                            timestampMs = System.currentTimeMillis(),
                        )
                    )
                    buildJsonObject {
                        put("error", "screenshot_unavailable")
                        put("reason", res.reason)
                    }
                }

                is RikkaAccessibilityService.ScreenshotOutcome.Success -> {
                    val ts = System.currentTimeMillis()
                    val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(ts))
                    val displayName = "Screenshot_${timestamp}.png"

                    // 1) Always write a cache copy — this is the path attached to the LLM as
                    //    inline vision (file:// uri readable by the encoder; reliable across
                    //    Android versions, regardless of MediaStore success).
                    // JPEG: a full-quality PNG of a 1440x3088 screen is several MB to encode and attach.
                    val cacheFile = File(File(context.cacheDir, SCREENSHOT_CACHE_DIR), "screen-$ts.jpg")
                    try {
                        FileOutputStream(cacheFile).use { os ->
                            res.bitmap.compress(Bitmap.CompressFormat.JPEG, SCREENSHOT_JPEG_QUALITY, os)
                        }
                    } catch (t: Throwable) {
                        res.bitmap.recycle()
                        return@withService buildJsonObject {
                            put("error", "write_failed")
                            put("reason", t.message ?: t::class.simpleName ?: "unknown")
                        }
                    }

                    // 2) Save a user-visible copy to Pictures/RikkaHub/Screenshots — visible in
                    //    Gallery, the Files app, and the list_files / find_files tools.
                    val galleryPath: String? = if (keep) saveToGallery(context, res.bitmap, displayName) else null
                    val screenW = res.bitmap.width
                    val screenH = res.bitmap.height
                    res.bitmap.recycle()
                    val (imageW, imageH) = me.rerere.ai.util.encodedImageSize(screenW, screenH)

                    svc.appendLog(
                        ActionLogEntry(
                            type = "take_screenshot",
                            paramsSummary = "ok ${cacheFile.length() / 1024}KB display=$displayId" +
                                when {
                                    !keep -> " private"
                                    galleryPath != null -> " gallery=$galleryPath"
                                    else -> " gallery=fail"
                                },
                            success = true,
                            timestampMs = ts,
                        )
                    )

                    buildJsonObject {
                        put("file_path", cacheFile.absolutePath)
                        if (keep) {
                            put("gallery_path", galleryPath ?: "(gallery_save_failed)")
                            put("saved_to", "Pictures/$PICTURES_SUBDIR")
                        } else {
                            put("saved_to", "app cache only (not in the Gallery)")
                        }
                        put("screen_state", screenStateJson(svc, screenChanged = null))
                        // P2 - the image the model sees is smaller than the screen: say by how much,
                        // and how to tap what it sees.
                        put("screen_size", kotlinx.serialization.json.buildJsonArray { add(screenW); add(screenH) })
                        put("image_size", kotlinx.serialization.json.buildJsonArray { add(imageW); add(imageH) })
                        put("scale", if (imageW > 0) screenW.toDouble() / imageW else 1.0)
                        put("tap_hint", SCREENSHOT_TAP_HINT)
                    // A captured screenshot is a file on disk; check it is
                    // actually there and non-empty rather than trusting the encoder's return.
                    }.withEffect(
                        if (cacheFile.isFile && cacheFile.length() > 0) {
                            me.rerere.rikkahub.data.ai.tools.ToolEffect.VERIFIED
                        } else {
                            me.rerere.rikkahub.data.ai.tools.ToolEffect.DISPATCHED
                        },
                    )
                }
            }
        }

        val parts = mutableListOf<UIMessagePart>()
        outcome.jsonObject["file_path"]?.jsonPrimitive?.contentOrNull?.let { fp ->
            parts.add(UIMessagePart.Image(url = "file://$fp"))
        }
        parts.add(UIMessagePart.Text(outcome.toString()))
        parts
    }
)

/**
 * Persist [bitmap] as a PNG into the device gallery at Pictures/Axon/Screenshots/.
 *
 * Q+ (API 29+): use MediaStore (no permission required for own-app inserts; visible to
 * the user's Gallery app via media indexing).
 *
 * Pre-Q (API 26-28): write directly to the public Pictures directory. WRITE_EXTERNAL_STORAGE
 * is granted from the manifest's pre-Q permission; if it isn't, the write throws and we
 * return null — the LLM still gets the cache copy, only the gallery copy is missing.
 *
 * Returns the absolute on-device path the user can navigate to, or null on any failure.
 */
private fun saveToGallery(context: Context, bitmap: Bitmap, displayName: String): String? {
    return runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/$PICTURES_SUBDIR"
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri: Uri = context.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                values
            ) ?: return null

            context.contentResolver.openOutputStream(uri)?.use { os ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, os)
            } ?: run {
                context.contentResolver.delete(uri, null, null)
                return null
            }

            val finalize = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            context.contentResolver.update(uri, finalize, null, null)

            // Resolve the public on-device path for the JSON envelope and ActionLog.
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.Images.Media.DATA),
                null, null, null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                ?: "Pictures/$PICTURES_SUBDIR/$displayName"
        } else {
            val pictures = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            val targetDir = File(pictures, PICTURES_SUBDIR).apply { mkdirs() }
            val out = File(targetDir, displayName)
            FileOutputStream(out).use { os ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, os)
            }
            // Tell MediaScanner so the gallery picks it up promptly.
            android.media.MediaScannerConnection.scanFile(
                context, arrayOf(out.absolutePath), arrayOf("image/png"), null
            )
            out.absolutePath
        }
    }.getOrNull()
}

/**
 * One more try, about a second later, when the platform refused the capture as too soon after
 * the last one ("rate_limited": right after an approval card's own picture, or two in a row).
 * Every other failure comes back as it was.
 */
internal suspend fun captureWithRateLimitRetry(
    capture: suspend () -> RikkaAccessibilityService.ScreenshotOutcome,
    wait: suspend (Long) -> Unit = { delay(it) },
): RikkaAccessibilityService.ScreenshotOutcome {
    val first = capture()
    if ((first as? RikkaAccessibilityService.ScreenshotOutcome.Failure)?.reason != "rate_limited") return first
    wait(1_100L)
    return capture()
}

/** P2 - how to tap what a screenshot shows, whatever size the model receives it at. */
internal const val SCREENSHOT_TAP_HINT =
    "To tap something in this screenshot, pass nx and ny to tap: where it sits across and down the image on a " +
        "0-999 grid. Pixel x and y are screen pixels: image pixels times scale."
