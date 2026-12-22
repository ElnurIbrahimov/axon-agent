package me.rerere.rikkahub.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ApprovalPoint
import me.rerere.rikkahub.data.ai.tools.local.realScreenSize
import me.rerere.rikkahub.ui.components.message.tools.ApprovalSentence
import me.rerere.rikkahub.ui.components.message.tools.ApprovalTarget
import me.rerere.rikkahub.ui.components.message.tools.approvalSentence
import me.rerere.rikkahub.ui.components.message.tools.notificationPackage
import me.rerere.rikkahub.workflow.record.ScreenRecorder
import java.io.File

private const val TAG = "ApprovalPreview"

/** U2 - the sentence an approval asks in, with the app named the way the launcher names it. */
fun approvalSentenceFor(context: Context, tool: UIMessagePart.Tool): ApprovalSentence {
    val point = ApprovalPoint.of(tool)
    val args = tool.inputAsJson()
    val target = point?.let { ApprovalTarget(it.label, it.packageName?.let { pkg -> appLabelOf(context, pkg) }) }
        ?: pageTarget(tool)
        ?: notificationTarget(context, tool.toolName, args)
    val ownChat = me.rerere.rikkahub.data.telegram.TelegramBotPreferences.lastReadDefaultChatId?.toString()
    // A calendar edit names the event and its calendar, read from the phone's calendar now.
    val calendar = if (tool.toolName.startsWith("calendar_")) {
        me.rerere.rikkahub.data.ai.tools.local.calendarCallSummary(context, tool.toolName, args as? JsonObject)
    } else {
        null
    }
    val sentence = approvalSentence(tool.toolName, args, target, ownTelegramChat = ownChat, calendar = calendar)
    // A paid image, video or song says which one of the day it is (counts, not prices).
    return me.rerere.rikkahub.data.ai.media.MediaLedger.approvalNote(tool.toolName)
        ?.let { note -> sentence.copy(text = "${sentence.text} ($note)") }
        ?: sentence
}

/** The button and site of a browser press that asked because of what it commits (SensitiveTargets). */
private fun pageTarget(tool: UIMessagePart.Tool): ApprovalTarget? {
    if (tool.toolName !in me.rerere.rikkahub.data.ai.tools.local.BROWSER_PRESS_TOOLS) return null
    return me.rerere.rikkahub.data.ai.tools.SensitiveTargets.of(tool)?.let { ApprovalTarget(it.label, it.packageName) }
}

/** A notification reply or button press names the app the notification came from, read off its key. */
private fun notificationTarget(context: Context, toolName: String, args: JsonElement?): ApprovalTarget? {
    if (toolName != "notification_reply" && toolName != "notification_action_click") return null
    val key = ((args as? JsonObject)?.get("notification_key") as? JsonPrimitive)?.contentOrNull
    val label = notificationPackage(key)?.let { appLabelOf(context, it) } ?: return null
    return ApprovalTarget(null, label)
}

/** The launcher's name for [packageName], or null when it is not installed or cannot be read. */
internal fun appLabelOf(context: Context, packageName: String): String? =
    runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    }.onFailure { Log.w(TAG, "no label for $packageName: ${it.message}") }.getOrNull()

/**
 * U2 - "approve what you see": when a screen call asks, a small picture of the spot it will touch
 * with a ring around it, taken while that app is still in front. It stays in the app's private
 * cache, is shown only to the owner (never to the model), and is swept after a day. Password
 * managers, the system bars and Axon itself are never pictured.
 */
object ApprovalCrops {
    private const val DIR = "approval-crops"
    private const val MAX_AGE_MS = 24L * 60 * 60 * 1000
    private const val CAPTURE_TIMEOUT_MS = 1_500L
    private const val JPEG_QUALITY = 85
    private const val RING_COLOR = 0xFFFFB300.toInt()
    private const val RING_STROKE = 6f
    private const val HALO_STROKE = 2f
    private const val MAX_NAME = 96
    private val UNSAFE = Regex("[^A-Za-z0-9_-]")

    fun fileFor(context: Context, toolCallId: String): File? =
        File(dir(context), nameFor(toolCallId)).takeIf { it.isFile }

    /** Takes the picture for [toolCallId] when the screen can be captured; a failure only means no picture. */
    suspend fun capture(context: Context, toolCallId: String, point: ApprovalPoint) {
        val svc = RikkaAccessibilityService.instance ?: return
        if (ScreenRecorder.isDenylistedPackage(point.packageName)) return
        FingerRing.hideAll(svc)
        val outcome = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { svc.captureScreenshot(0) }
        val shot = outcome as? RikkaAccessibilityService.ScreenshotOutcome.Success
        if (shot == null) {
            val why = (outcome as? RikkaAccessibilityService.ScreenshotOutcome.Failure)?.reason ?: "timed out"
            Log.d(TAG, "no picture for $toolCallId: $why")
            return
        }
        val (screenW, screenH) = realScreenSize(svc)
        withContext(Dispatchers.IO) {
            try {
                sweep(context)
                val full = shot.bitmap
                val sx = if (screenW > 0) full.width.toFloat() / screenW else 1f
                val sy = if (screenH > 0) full.height.toFloat() / screenH else 1f
                val px = (point.x * sx).toInt()
                val py = (point.y * sy).toInt()
                val r = (point.radius * sx).toInt().coerceAtLeast(1)
                val box = cropBox(full.width, full.height, px, py, r)
                val region = Bitmap.createBitmap(full, box.left, box.top, box.width, box.height)
                val crop = region.copy(Bitmap.Config.ARGB_8888, true)
                if (region !== full) region.recycle()
                full.recycle()
                drawRing(crop, (px - box.left).toFloat(), (py - box.top).toFloat(), r.toFloat())
                val out = File(dir(context).apply { mkdirs() }, nameFor(toolCallId))
                out.outputStream().use { crop.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
                crop.recycle()
            } catch (t: Throwable) {
                Log.w(TAG, "approval picture failed for $toolCallId", t)
            }
        }
    }

    private fun drawRing(bitmap: Bitmap, cx: Float, cy: Float, r: Float) {
        val canvas = Canvas(bitmap)
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = RING_STROKE + HALO_STROKE * 2
            color = Color.WHITE
        }
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = RING_STROKE
            color = RING_COLOR
        }
        canvas.drawCircle(cx, cy, r, halo)
        canvas.drawCircle(cx, cy, r, ring)
    }

    private fun sweep(context: Context) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        dir(context).listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
    }

    private fun dir(context: Context) = File(context.cacheDir, DIR)

    /** Tool call ids come from the model's provider: only letters, digits, - and _ go into a file name. */
    internal fun nameFor(toolCallId: String): String = toolCallId.replace(UNSAFE, "_").take(MAX_NAME) + ".jpg"
}

/** U2 - the crop around a point, in bitmap pixels. */
internal data class CropBox(val left: Int, val top: Int, val width: Int, val height: Int)

/** About three rings wide, never smaller than [MIN_CROP_W] x [MIN_CROP_H], kept on the screen. */
internal fun cropBox(screenW: Int, screenH: Int, x: Int, y: Int, radius: Int): CropBox {
    val w = maxOf(MIN_CROP_W, radius * 6).coerceAtMost(screenW)
    val h = maxOf(MIN_CROP_H, radius * 4).coerceAtMost(screenH)
    val left = (x - w / 2).coerceIn(0, screenW - w)
    val top = (y - h / 2).coerceIn(0, screenH - h)
    return CropBox(left, top, w, h)
}

private const val MIN_CROP_W = 480
private const val MIN_CROP_H = 300
