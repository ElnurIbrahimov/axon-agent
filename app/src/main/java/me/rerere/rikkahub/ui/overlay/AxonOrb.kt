package me.rerere.rikkahub.ui.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.content.ContextCompat
import me.rerere.rikkahub.R
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * The Axon orb: the clay disc with the neuron mark, and a thin ring around it that says what
 * Axon is doing. It is the one shared piece of every floating surface (the assistant's bubble,
 * the reply bubble, the agent pill, the panel's handle), so they read as one family.
 */
enum class OrbState {
    /** Nothing running: the disc alone. */
    IDLE,

    /** Taking voice in: the ring breathes. */
    LISTENING,

    /** Thinking, writing or acting: an arc runs round the ring. */
    WORKING,

    /** A step waits for the owner's OK: an amber ring. */
    NEEDS_YOU,

    /** Finished: a sage ring with a tick. */
    DONE,

    /** It stopped on an error: a red ring with a mark. */
    FAILED,
}

/** The family's colours and measures; overlays sit over any app, so they carry their own. */
object OverlayStyle {
    const val CLAY = 0xFFD97757.toInt()
    const val CREAM = 0xFFFAF6EE.toInt()

    /** The smoked surface of the pill, badges and drop target: warm graphite, nearly opaque. */
    const val SMOKE = 0xF21C1B19.toInt()
    const val HAIRLINE = 0x14FFFFFF
    const val TEXT_PRIMARY = 0xFFF5F2EC.toInt()
    const val TEXT_SECONDARY = 0xA6F5F2EC.toInt()
    const val AMBER = 0xFFF2B544.toInt()
    const val SAGE = 0xFF8CC09A.toInt()
    const val RED = 0xFFE5534B.toInt()

    /** The working ring on light surfaces (cream would vanish there): the theme's clay ink. */
    const val CLAY_INK = 0xFFBB5836.toInt()

    /** Ring stroke as a share of the orb's diameter, and the gap between disc and ring. */
    const val RING_STROKE = 0.055f
    const val RING_GAP = 0.05f

    fun ringColor(state: OrbState): Int = when (state) {
        OrbState.IDLE -> Color.TRANSPARENT
        OrbState.LISTENING, OrbState.WORKING -> CREAM
        OrbState.NEEDS_YOU -> AMBER
        OrbState.DONE -> SAGE
        OrbState.FAILED -> RED
    }

    /** Inter (variable), for the overlay views that are not Compose; set the weight with [weight]. */
    fun inter(context: Context): Typeface =
        androidx.core.content.res.ResourcesCompat.getFont(context, R.font.inter_variable) ?: Typeface.DEFAULT

    /** The variation setting for an Inter weight (400 regular, 600 semibold). */
    fun weight(weight: Int): String = "'wght' $weight"

    fun dp(context: Context, value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics)

    /** A confirming buzz: CONFIRM where it exists (Android 11+), a key tap before. */
    val CONFIRM_HAPTIC: Int =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            android.view.HapticFeedbackConstants.CONFIRM
        } else {
            android.view.HapticFeedbackConstants.VIRTUAL_KEY
        }

    /** True when the phone's animations are off: rings hold still. */
    fun animationsOff(context: Context): Boolean = runCatching {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.onFailure { android.util.Log.w("AxonOrb", "animation scale unreadable", it) }.getOrDefault(false)
}

/**
 * Draws an orb into a square of side [size] at the canvas origin. [phase] (0..1) moves the
 * working arc and the listening breath. One routine for the overlay views and for Compose
 * (through the native canvas), so the orb is the same pixels everywhere.
 */
class OrbPainter(context: Context) {
    private val mark: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_axon_foreground)?.mutate()
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OverlayStyle.CLAY }
    private val highlight = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = OverlayStyle.CREAM
    }
    private val glyphDisc = Paint(Paint.ANTI_ALIAS_FLAG)
    private val oval = RectF()

    private val backing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OverlayStyle.SMOKE }

    /**
     * [backing]: a smoked disc behind the ring, for an orb over any app (the ring reads on white
     * and black alike). [onLight]: the orb sits on a light surface, so a working ring takes clay ink.
     */
    fun draw(canvas: Canvas, size: Float, state: OrbState, phase: Float, backing: Boolean = false, onLight: Boolean = false) {
        val c = size / 2f
        val stroke = size * OverlayStyle.RING_STROKE
        // Over other apps the ring sits inside a thin graphite rim, so a cream ring still reads
        // on a white screen. The disc keeps one size in every state.
        val rim = if (backing) size * 0.035f else 0f
        val ringRadius = c - rim - stroke / 2f
        val discRadius = ringRadius - stroke / 2f - size * OverlayStyle.RING_GAP
        if (backing && state != OrbState.IDLE) canvas.drawCircle(c, c, c, this.backing)
        canvas.drawCircle(c, c, discRadius, disc)
        // A faint light edge on top of the disc: it reads as an object, not a flat dot.
        highlight.strokeWidth = size * 0.012f
        highlight.color = 0x33FFFFFF
        canvas.drawCircle(c, c, discRadius - highlight.strokeWidth / 2f, highlight)
        mark?.let {
            val inset = (c - discRadius).toInt()
            it.setBounds(inset, inset, (size - inset).toInt(), (size - inset).toInt())
            it.draw(canvas)
        }
        if (state == OrbState.IDLE) return
        ring.strokeWidth = stroke
        val moving = state == OrbState.WORKING || state == OrbState.LISTENING
        ring.color = if (moving && onLight && !backing) OverlayStyle.CLAY_INK else OverlayStyle.ringColor(state)
        oval.set(c - ringRadius, c - ringRadius, c + ringRadius, c + ringRadius)
        when (state) {
            OrbState.WORKING -> {
                ring.alpha = 0x40
                canvas.drawOval(oval, ring)
                ring.alpha = 0xFF
                canvas.drawArc(oval, phase * 360f - 90f, 110f, false, ring)
            }
            OrbState.LISTENING -> {
                ring.alpha = (0x55 + 0xAA * (0.5f + 0.5f * sin(phase * 2f * PI.toFloat()))).toInt().coerceIn(0, 0xFF)
                canvas.drawOval(oval, ring)
            }
            else -> {
                ring.alpha = 0xFF
                canvas.drawOval(oval, ring)
            }
        }
        // Done and failed carry a small mark at the lower right, on a disc of the ring colour.
        if (state == OrbState.DONE || state == OrbState.FAILED || state == OrbState.NEEDS_YOU) {
            val r = size * 0.17f
            val bx = size - r * 1.05f
            val by = size - r * 1.05f
            glyphDisc.color = OverlayStyle.ringColor(state)
            canvas.drawCircle(bx, by, r, glyphDisc)
            glyph.strokeWidth = r * 0.28f
            glyph.color = if (state == OrbState.NEEDS_YOU) 0xFF1C1B19.toInt() else OverlayStyle.CREAM
            when (state) {
                OrbState.DONE -> {
                    canvas.drawLine(bx - r * 0.45f, by + r * 0.02f, bx - r * 0.1f, by + r * 0.38f, glyph)
                    canvas.drawLine(bx - r * 0.1f, by + r * 0.38f, bx + r * 0.5f, by - r * 0.35f, glyph)
                }
                else -> {
                    canvas.drawLine(bx, by - r * 0.45f, bx, by + r * 0.1f, glyph)
                    canvas.drawPoint(bx, by + r * 0.45f, glyph)
                }
            }
        }
    }
}

/**
 * The orb as a plain view, for windows over other apps (they have no lifecycle owner for
 * Compose). [badge] is a short count ("+2") on a smoked pill at the upper right.
 */
class AxonOrbView @JvmOverloads constructor(
    context: Context,
    attrs: android.util.AttributeSet? = null,
) : View(context, attrs) {
    private val painter = OrbPainter(context)
    private var phase = 0f
    private var animator: ValueAnimator? = null
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OverlayStyle.SMOKE }
    private val badgeEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = OverlayStyle.HAIRLINE
        strokeWidth = OverlayStyle.dp(context, 1f)
    }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = OverlayStyle.TEXT_PRIMARY
        textAlign = Paint.Align.CENTER
        textSize = OverlayStyle.dp(context, 10.5f)
        typeface = OverlayStyle.inter(context)
        fontVariationSettings = OverlayStyle.weight(600)
    }
    private val badgeRect = RectF()

    var state: OrbState = OrbState.IDLE
        set(value) {
            if (field == value) return
            field = value
            syncAnimation()
            invalidate()
        }

    var badge: String? = null
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private fun syncAnimation() {
        val moving = (state == OrbState.WORKING || state == OrbState.LISTENING) && isAttachedToWindow &&
            shown && !OverlayStyle.animationsOff(context)
        if (!moving) {
            animator?.cancel()
            animator = null
            phase = 0.15f
            return
        }
        if (animator != null) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (state == OrbState.LISTENING) 1_600L else 1_100L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimation()
    }

    private var shown = true

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        shown = isVisible
        syncAnimation()
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val size = min(width, height).toFloat()
        painter.draw(canvas, size, state, phase, backing = true)
        val text = badge ?: return
        val h = size * 0.34f
        val w = maxOf(h, badgeText.measureText(text) + h * 0.7f)
        badgeRect.set(size - w, 0f, size, h)
        canvas.drawRoundRect(badgeRect, h / 2f, h / 2f, badgePaint)
        canvas.drawRoundRect(badgeRect, h / 2f, h / 2f, badgeEdge)
        val baseline = badgeRect.centerY() - (badgeText.descent() + badgeText.ascent()) / 2f
        canvas.drawText(text, badgeRect.centerX(), baseline, badgeText)
    }
}
