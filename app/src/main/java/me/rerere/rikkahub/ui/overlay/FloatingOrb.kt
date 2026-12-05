package me.rerere.rikkahub.ui.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import androidx.core.content.edit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private const val TAG = "FloatingOrb"
private const val ORB_DP = 56f
private const val EDGE_MARGIN_DP = 4f
private const val TARGET_DP = 72f
private const val TARGET_BOTTOM_DP = 104f
private const val TARGET_HIT_DP = 76f

/** The x a released orb snaps to: whichever screen edge its centre is nearer. */
internal fun snappedBubbleX(left: Int, bubbleSize: Int, screenWidth: Int, margin: Int): Int {
    val centre = left + bubbleSize / 2
    return if (centre < screenWidth / 2) margin else screenWidth - bubbleSize - margin
}

/** True when the orb's centre is within [hitRadius] of the drop target's centre. */
internal fun overDismissTarget(bubbleCx: Int, bubbleCy: Int, targetCx: Int, targetCy: Int, hitRadius: Int): Boolean =
    hypot((bubbleCx - targetCx).toDouble(), (bubbleCy - targetCy).toDouble()) <= hitRadius

/** Window calls can race a removed view or a revoked overlay permission; log, never crash. */
private fun WindowManager.safely(action: String, block: WindowManager.() -> Unit) {
    runCatching { block() }.onFailure { Log.w(TAG, "orb $action failed", it) }
}

/**
 * An orb floating over other apps (TYPE_APPLICATION_OVERLAY): drag it anywhere and it settles
 * on the nearer edge with a small overshoot; drag it down and a drop target rises at the bottom
 * that pulls the orb in (with a tick) when it comes close; let go there to send it away. Tap
 * it for [onTap]. The assistant's bubble and the reply bubble are both one of these. Built on
 * the application context and removed on [hide], so it holds no screen.
 */
class FloatingOrb(
    private val prefsName: String,
    private val defaultYFraction: Float,
    private val onTap: () -> Unit,
    private val onDismiss: () -> Unit,
) {
    private var orb: AxonOrbView? = null
    private var params: WindowManager.LayoutParams? = null
    private var target: DropTargetView? = null
    private var targetParams: WindowManager.LayoutParams? = null

    val isShowing: Boolean get() = orb != null
    val view: AxonOrbView? get() = orb

    fun canShow(context: Context): Boolean = Settings.canDrawOverlays(context)

    @SuppressLint("ClickableViewAccessibility")
    fun show(context: Context, description: String): AxonOrbView? {
        val app = context.applicationContext
        orb?.let { return it }
        if (!canShow(app)) return null
        val wm = app.getSystemService(WindowManager::class.java) ?: return null
        val size = OverlayStyle.dp(app, ORB_DP).roundToInt()
        val margin = OverlayStyle.dp(app, EDGE_MARGIN_DP).roundToInt()
        val screen = app.resources.displayMetrics
        val prefs = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val right = prefs.getBoolean("right", true)
        val y = prefs.getInt("y", (screen.heightPixels * defaultYFraction).roundToInt())
            .coerceIn(0, (screen.heightPixels - size).coerceAtLeast(0))

        val view = AxonOrbView(app).apply {
            contentDescription = description
            // A real click: TalkBack's double-tap and a plain tap both land here.
            setOnClickListener { onTap() }
            elevation = OverlayStyle.dp(app, 8f)
            // A soft shadow under the disc only (the ring stays crisp).
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, outline: android.graphics.Outline) {
                    val inset = (v.width * (OverlayStyle.RING_STROKE + OverlayStyle.RING_GAP)).roundToInt()
                    outline.setOval(inset, inset, v.width - inset, v.height - inset)
                }
            }
        }
        val lp = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (right) screen.widthPixels - size - margin else margin
            this.y = y
        }

        val slop = ViewConfiguration.get(app).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var captured = false
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = lp.x
                    startY = lp.y
                    dragging = false
                    captured = false
                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true
                        v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                        showTarget(app, wm)
                    }
                    if (dragging) {
                        val freeX = (startX + dx).roundToInt()
                        val freeY = (startY + dy).roundToInt()
                        val (tcx, tcy) = targetCentre(app)
                        val hit = OverlayStyle.dp(app, TARGET_HIT_DP).roundToInt()
                        val near = overDismissTarget(freeX + size / 2, freeY + size / 2, tcx, tcy, hit)
                        if (near != captured) {
                            captured = near
                            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            target?.setActive(near)
                        }
                        // Pulled into the target while close; free again once it leaves.
                        lp.x = if (near) tcx - size / 2 else freeX
                        lp.y = if (near) tcy - size / 2 else freeY
                        wm.safely("move") { updateViewLayout(v, lp) }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    if (!dragging) {
                        if (event.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                    } else if (captured) {
                        v.performHapticFeedback(me.rerere.rikkahub.ui.overlay.OverlayStyle.CONFIRM_HAPTIC)
                        // Let go of it now: a show() during the sink builds a fresh orb, and the
                        // sink's end only removes this one.
                        orb = null
                        params = null
                        onDismiss()
                        v.animate().scaleX(0.4f).scaleY(0.4f).alpha(0f).setDuration(160).withEndAction {
                            hideTarget(wm)
                            wm.safely("remove") { removeView(v) }
                        }.start()
                    } else {
                        hideTarget(wm)
                        val endX = snappedBubbleX(lp.x, size, screen.widthPixels, margin)
                        lp.y = lp.y.coerceIn(0, (screen.heightPixels - size).coerceAtLeast(0))
                        animateX(wm, v, lp, endX)
                        prefs.edit {
                            putBoolean("right", endX > margin)
                            putInt("y", lp.y)
                        }
                    }
                    dragging = false
                    true
                }

                else -> false
            }
        }

        var added = false
        wm.safely("add") {
            addView(view, lp)
            added = true
        }
        if (!added) return null
        orb = view
        params = lp
        // Arrives with a small grow, unless the phone's animations are off.
        if (!OverlayStyle.animationsOff(app)) {
            view.scaleX = 0.6f
            view.scaleY = 0.6f
            view.alpha = 0f
            view.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(220)
                .setInterpolator(OvershootInterpolator(1.4f)).start()
        }
        return view
    }

    fun hide(context: Context) {
        val wm = context.applicationContext.getSystemService(WindowManager::class.java) ?: return
        orb?.let { wm.safely("remove") { removeView(it) } }
        orb = null
        params = null
        hideTarget(wm)
    }

    private fun animateX(wm: WindowManager, view: View, lp: WindowManager.LayoutParams, endX: Int) {
        ValueAnimator.ofInt(lp.x, endX).apply {
            duration = 280
            interpolator = OvershootInterpolator(1.1f)
            addUpdateListener {
                if (orb !== view) return@addUpdateListener
                lp.x = it.animatedValue as Int
                wm.safely("snap") { updateViewLayout(view, lp) }
            }
            start()
        }
    }

    private fun targetCentre(context: Context): Pair<Int, Int> {
        val metrics = context.resources.displayMetrics
        val bottom = OverlayStyle.dp(context, TARGET_BOTTOM_DP).roundToInt()
        return metrics.widthPixels / 2 to metrics.heightPixels - bottom
    }

    private fun showTarget(context: Context, wm: WindowManager) {
        if (target != null) return
        val size = OverlayStyle.dp(context, TARGET_DP).roundToInt()
        val (cx, cy) = targetCentre(context)
        val view = DropTargetView(context)
        val lp = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = cx - size / 2
            y = cy - size / 2
        }
        var added = false
        wm.safely("show target") {
            addView(view, lp)
            added = true
        }
        if (!added) return
        target = view
        targetParams = lp
        view.alpha = 0f
        view.translationY = OverlayStyle.dp(context, 24f)
        view.animate().alpha(1f).translationY(0f).setDuration(180).setInterpolator(DecelerateInterpolator()).start()
    }

    private fun hideTarget(wm: WindowManager) {
        target?.let { wm.safely("hide target") { removeView(it) } }
        target = null
        targetParams = null
    }
}

/** The drop target: a smoked disc with a cross; it swells and brightens when the orb is in. */
private class DropTargetView(context: Context) : View(context) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OverlayStyle.SMOKE }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = OverlayStyle.dp(context, 1f)
        color = OverlayStyle.HAIRLINE
    }
    private val cross = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = OverlayStyle.dp(context, 2.2f)
        color = OverlayStyle.TEXT_SECONDARY
    }
    private var active = false

    fun setActive(on: Boolean) {
        active = on
        cross.color = if (on) OverlayStyle.TEXT_PRIMARY else OverlayStyle.TEXT_SECONDARY
        animate().scaleX(if (on) 1.12f else 1f).scaleY(if (on) 1.12f else 1f).setDuration(140).start()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val c = width / 2f
        val r = c * 0.86f
        canvas.drawCircle(c, c, r, fill)
        canvas.drawCircle(c, c, r - edge.strokeWidth / 2f, edge)
        if (active) {
            edge.color = OverlayStyle.CREAM
            canvas.drawCircle(c, c, r - edge.strokeWidth / 2f, edge)
            edge.color = OverlayStyle.HAIRLINE
        }
        val arm = r * 0.26f
        canvas.drawLine(c - arm, c - arm, c + arm, c + arm, cross)
        canvas.drawLine(c + arm, c - arm, c - arm, c + arm, cross)
    }
}
