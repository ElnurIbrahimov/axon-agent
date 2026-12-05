package me.rerere.rikkahub.ui.pages.artifact

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.Log
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * U3 - small pictures of saved artifacts for the gallery grid, drawn from a web view that is
 * already showing one (its card in a chat, or the full-screen page). They live in the app's
 * cache by artifact id; a tile without one shows its kind instead.
 */
object ArtifactThumbs {
    private const val TAG = "ArtifactThumbs"
    private const val DIR = "artifact-thumbs"
    private const val WIDTH_PX = 480
    private const val JPEG_QUALITY = 82
    private const val MAX_NAME = 96
    private val UNSAFE = Regex("[^A-Za-z0-9_-]")

    /** How long a page gets after it loads to finish drawing before its picture is taken. */
    const val SETTLE_MS = 700L

    fun fileFor(context: Context, artifactId: String): File? =
        File(File(context.cacheDir, DIR), nameFor(artifactId)).takeIf { it.isFile }

    /** Draws [view]'s visible page at thumbnail size and keeps it for [artifactId]. Call on the main thread. */
    suspend fun capture(context: Context, artifactId: String, view: android.webkit.WebView) {
        if (view.width <= 0 || view.height <= 0) return
        val scale = WIDTH_PX.toFloat() / view.width
        val height = (view.height * scale).toInt().coerceAtLeast(1)
        val bitmap = try {
            createBitmap(WIDTH_PX, height).also { picture ->
                val canvas = Canvas(picture)
                canvas.scale(scale, scale)
                view.draw(canvas)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "thumbnail draw failed for $artifactId", t)
            return
        }
        withContext(Dispatchers.IO) {
            try {
                val out = File(File(context.cacheDir, DIR).apply { mkdirs() }, nameFor(artifactId))
                out.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
            } catch (e: Exception) {
                Log.w(TAG, "thumbnail save failed for $artifactId", e)
            } finally {
                bitmap.recycle()
            }
        }
    }

    internal fun nameFor(artifactId: String): String = artifactId.replace(UNSAFE, "_").take(MAX_NAME) + ".jpg"
}
