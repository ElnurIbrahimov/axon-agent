package me.rerere.rikkahub.service

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import me.rerere.rikkahub.ui.overlay.OverlayStyle
import kotlin.math.roundToInt

/**
 * P9b - "show the finger": a ring flashes for a moment where the agent tapped, so the owner sees
 * what it pressed. An accessibility overlay (no extra permission), never touchable, gone in about
 * [SHOW_MS] and taken down before any screenshot.
 */
object FingerRing {
    private const val TAG = "FingerRing"
    const val SHOW_MS = 300L
    private const val SIZE_DP = 44f

    private val main = Handler(Looper.getMainLooper())
    private val shown = mutableListOf<View>()

    /** The ring's top-left corner for a tap at ([x], [y]) with a ring [size] pixels wide. */
    internal fun origin(x: Float, y: Float, size: Int): Pair<Int, Int> =
        (x - size / 2f).roundToInt() to (y - size / 2f).roundToInt()

    fun show(service: AccessibilityService, x: Float, y: Float) {
        main.post {
            val wm = service.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            val size = OverlayStyle.dp(service, SIZE_DP).roundToInt()
            val (left, top) = origin(x, y, size)
            val ring = RingView(service)
            val lp = WindowManager.LayoutParams(
                size,
                size,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = left
                this.y = top
            }
            try {
                wm.addView(ring, lp)
                shown += ring
                if (!OverlayStyle.animationsOff(service)) {
                    ring.scaleX = 0.6f
                    ring.scaleY = 0.6f
                    ring.animate().scaleX(1f).scaleY(1f).alpha(0f).setDuration(SHOW_MS).start()
                }
                main.postDelayed({ remove(wm, ring) }, SHOW_MS)
            } catch (t: Throwable) {
                Log.w(TAG, "ring not shown", t)
            }
        }
    }

    /** Takes every ring down now (a screenshot must not show one). */
    fun hideAll(context: Context) {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        main.post { shown.toList().forEach { remove(wm, it) } }
    }

    private fun remove(wm: WindowManager, ring: View) {
        if (!shown.remove(ring)) return
        try {
            wm.removeViewImmediate(ring)
        } catch (t: Throwable) {
            Log.w(TAG, "ring not removed", t)
        }
    }

    private class RingView(context: Context) : View(context) {
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = OverlayStyle.dp(context, 3f)
            color = OverlayStyle.CREAM
        }
        private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = OverlayStyle.dp(context, 5f)
            color = 0x66000000
        }

        override fun onDraw(canvas: Canvas) {
            val r = minOf(width, height) / 2f - OverlayStyle.dp(context, 3f)
            canvas.drawCircle(width / 2f, height / 2f, r, shadow)
            canvas.drawCircle(width / 2f, height / 2f, r, stroke)
        }
    }
}
