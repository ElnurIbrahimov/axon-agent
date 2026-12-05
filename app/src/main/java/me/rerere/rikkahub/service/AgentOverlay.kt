package me.rerere.rikkahub.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.overlay.AxonOrbView
import me.rerere.rikkahub.ui.overlay.OrbState
import me.rerere.rikkahub.ui.overlay.OverlayStyle
import kotlin.math.roundToInt

/** What the pill says: the plan step (or the tool) and how far the turn is. */
data class AgentOverlayStatus(
    /** The plan step in progress, when the model keeps a plan. */
    val planStep: String?,
    /** The tool this step runs (its wire name). */
    val toolName: String?,
    val stepIndex: Int,
    val maxSteps: Int,
)

/** The status for a step: the plan step the model is on, else the tool it runs. */
internal fun agentOverlayStatus(planStep: String?, toolName: String?, stepIndex: Int, maxSteps: Int) =
    AgentOverlayStatus(planStep?.takeIf { it.isNotBlank() }?.take(60), toolName, stepIndex, maxSteps)

/** The pill's first line: the plan step, else the tool in plain words. */
internal fun AgentOverlayStatus.headline(fallback: String): String =
    planStep ?: toolName?.let { me.rerere.rikkahub.ui.components.message.tools.humanToolName(it) } ?: fallback

/** How far along the turn is, 0..1. */
internal fun AgentOverlayStatus.progress(): Float =
    if (maxSteps <= 0) 0f else ((stepIndex + 1).toFloat() / maxSteps).coerceIn(0f, 1f)

/**
 * Only a step that acts on the phone's screen (taps, typing into other apps, opening apps)
 * brings the pill up. A turn that plans, searches or writes works in the background and its
 * notification shows it; a pill over every other app for that could not be dismissed.
 */
internal fun bringsUpAgentPill(toolName: String): Boolean =
    toolName in me.rerere.rikkahub.data.ai.tools.DeviceLock.SCREEN_TOOLS ||
        toolName in me.rerere.rikkahub.data.ai.tools.TOOL_FAMILIES.getValue("device control")

/**
 * The pill's window: an accessibility overlay through the running accessibility service (it needs
 * no "display over other apps", like the tap ring, and the screen guards skip it), else an app
 * overlay when that permission is granted, else none (no pill).
 */
internal fun agentPillWindowType(serviceConnected: Boolean, canDrawOverlays: Boolean): Int? = when {
    serviceConnected -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    canDrawOverlays -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    else -> null
}

/**
 * The agent pill: a smoked capsule at the top of the screen while the agent acts on the screen
 * (it appears with the turn's first step that does, see [bringsUpAgentPill]; not for a reply
 * that only works in the background). The working orb, what it does now ("Tap", or the plan step it is on), "Step 9 of 32"
 * under it, a hairline of progress along the bottom, and a round Stop. Hidden while Axon is
 * in front (the chat has its own Stop), and stepped out of the way of the agent's own gestures
 * ([passThrough]). FLAG_SECURE: the agent's screenshots show a blank box, not text to act on.
 * Drawn as an accessibility overlay while the accessibility service runs, else as an app overlay
 * with "display over other apps" ([agentPillWindowType]); no-ops without either.
 */
// The views are built on the application context and removed in hide(), so holding them
// here leaks no activity.
@SuppressLint("StaticFieldLeak")
object AgentOverlay {
    private const val TAG = "AgentOverlay"
    private const val PASS_THROUGH_SETTLE_MS = 50L

    /** How long the pill waits on the owner's answer before it goes. */
    private const val NEEDS_YOU_MAX_MS = 10 * 60_000L

    @Volatile private var root: FrameLayout? = null
    private var title: TextView? = null
    private var detail: TextView? = null
    private var progress: ProgressLine? = null
    private var params: WindowManager.LayoutParams? = null
    /** The window manager the pill was added through (the accessibility service's, or the app's). */
    private var windowManager: WindowManager? = null
    private var appContext: Context? = null

    // Axon in front: the pill steps aside.
    private var appInFront = false

    // A gesture is being dispatched: the pill steps aside.
    private var gestureActive = false
    private val lifecycleObserver = androidx.lifecycle.LifecycleEventObserver { _, event ->
        when (event) {
            androidx.lifecycle.Lifecycle.Event.ON_START -> { appInFront = true; applyPresence() }
            androidx.lifecycle.Lifecycle.Event.ON_STOP -> { appInFront = false; applyPresence() }
            else -> Unit
        }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * How many turns currently want the pill. A headless turn and an interactive turn can
     * overlap; whichever finishes first must not remove the pill the other still uses.
     * Main-thread confined (all mutations run on [mainHandler]).
     */
    private var activeTurns = 0

    /** P6 - true while a turn that acts on the screen is running (the pill is up). */
    val isWorking: Boolean get() = root != null && activeTurns > 0

    private var pauseButton: PauseButton? = null
    private var orbView: me.rerere.rikkahub.ui.overlay.AxonOrbView? = null

    /** P9b - the turn stopped on an approval: the pill stays, amber, until the owner answers. */
    private var waitingOnOwner = false
    private val needsYouTimeout = Runnable {
        waitingOnOwner = false
        if (activeTurns == 0) appContext?.let(::hideInternal)
    }
    private var pauseWatch: kotlinx.coroutines.Job? = null

    fun canShow(context: Context): Boolean =
        agentPillWindowType(RikkaAccessibilityService.instance != null, Settings.canDrawOverlays(context)) != null

    /** A turn began; the pill itself appears with its first [update]. */
    fun show(context: Context) {
        val app = context.applicationContext
        if (!canShow(app)) {
            Log.d(TAG, "show: no accessibility service and SYSTEM_ALERT_WINDOW not granted, no-op")
            return
        }
        mainHandler.post {
            activeTurns += 1
            appContext = app
            // A new turn: whatever waited on the owner was answered.
            waitingOnOwner = false
            mainHandler.removeCallbacks(needsYouTimeout)
            orbView?.state = me.rerere.rikkahub.ui.overlay.OrbState.WORKING
        }
    }

    /** What the agent does now: shows the pill once a step acts on the screen. */
    fun update(status: AgentOverlayStatus) {
        mainHandler.post {
            val app = appContext ?: return@post
            if (activeTurns == 0) return@post
            if (root == null) {
                if (status.toolName == null || !bringsUpAgentPill(status.toolName)) return@post
                showInternal(app)
            }
            bind(app, status)
        }
    }

    fun hide(context: Context) {
        val app = context.applicationContext
        mainHandler.post {
            activeTurns = (activeTurns - 1).coerceAtLeast(0)
            if (activeTurns == 0 && !waitingOnOwner) hideInternal(app)
        }
    }

    /**
     * P9b - the turn stopped to ask the owner (a tool waits for approval): the pill stays up with
     * an amber orb and says so, instead of vanishing as if the job were done. A tap opens Axon.
     */
    fun needsYou(context: Context) {
        val app = context.applicationContext
        mainHandler.post {
            if (root == null) return@post
            waitingOnOwner = true
            orbView?.state = me.rerere.rikkahub.ui.overlay.OrbState.NEEDS_YOU
            title?.text = app.getString(R.string.agent_overlay_needs_you)
            detail?.text = app.getString(R.string.agent_overlay_needs_you_detail)
            progress?.setFraction(0f)
            mainHandler.removeCallbacks(needsYouTimeout)
            mainHandler.postDelayed(needsYouTimeout, NEEDS_YOU_MAX_MS)
        }
    }

    /**
     * Runs [block] (a gesture the agent dispatches; call it inside the gesture lock) with the
     * pill invisible and untouchable, after waiting for the window change to take effect.
     */
    suspend fun <T> passThrough(context: Context, block: suspend () -> T): T {
        val shown = withContext(Dispatchers.Main.immediate) {
            gestureActive = true
            applyPresence()
            root != null
        }
        try {
            // The window manager applies a layout change a frame or two later; a gesture sent
            // at once would still land on the pill.
            if (shown) kotlinx.coroutines.delay(PASS_THROUGH_SETTLE_MS)
            return block()
        } finally {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) {
                gestureActive = false
                applyPresence()
            }
        }
    }

    /** Shows or hides the pill for the current state (main thread). */
    private fun applyPresence() {
        val view = root ?: return
        val lp = params ?: return
        val away = appInFront || gestureActive
        lp.flags = if (away) {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        lp.alpha = if (away) 0f else 1f
        view.visibility = if (away) View.INVISIBLE else View.VISIBLE
        val wm = windowManager ?: return
        runCatching { wm.updateViewLayout(view, lp) }
            .onFailure { Log.w(TAG, "updateViewLayout failed", it) }
    }

    /** P6 - Pause on the pill: the next screen action waits; Resume lets it go on. */
    private fun togglePause() {
        val gate = me.rerere.rikkahub.data.ai.tools.local.AgentPause
        if (gate.isPaused) gate.resume() else gate.pause(gate.OWNER_BUTTON)
    }

    /** Stop every running turn and every running workflow (the Quick Settings "Stop agent" tile does the same). */
    private fun stopAll() {
        me.rerere.rikkahub.data.ai.tools.local.AgentPause.resume()
        scope.launch {
            // P6 - a recorded workflow driving the phone stops too, not only chat turns.
            runCatching { org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.workflow.execution.WorkflowEngine>() }
                .onFailure { Log.w(TAG, "stop: workflow engine unavailable", it) }
                .getOrNull()
                ?.let { engine -> engine.activeRuns.value.keys.forEach(engine::requestAbort) }
            val chatService = runCatching { org.koin.core.context.GlobalContext.get().get<ChatService>() }
                .onFailure { Log.w(TAG, "stop: chat service unavailable", it) }
                .getOrNull() ?: return@launch
            chatService.generatingConversationIds().forEach { id ->
                runCatching { chatService.stopGeneration(id) }
                    .onFailure { Log.w(TAG, "stop failed for $id", it) }
            }
        }
    }

    private fun bind(app: Context, status: AgentOverlayStatus) {
        title?.text = status.headline(app.getString(R.string.agent_overlay_working))
        detail?.text = if (status.maxSteps > 0) {
            app.getString(R.string.agent_overlay_step, (status.stepIndex + 1).toString(), status.maxSteps.toString())
        } else {
            null
        }
        progress?.setFraction(status.progress())
    }

    private fun showInternal(app: Context) {
        if (root != null) return
        // Without "display over other apps" the pill goes in through the accessibility service, as
        // the tap ring does: Stop, Pause and the owner's tap-to-pause then work with it off.
        val service = RikkaAccessibilityService.instance
        val type = agentPillWindowType(service != null, Settings.canDrawOverlays(app)) ?: run {
            Log.d(TAG, "showInternal: no accessibility service and no overlay permission")
            return
        }
        val wmContext: Context = if (type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY && service != null) service else app
        val wm = wmContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        fun dp(v: Float) = OverlayStyle.dp(app, v).roundToInt()
        val built = buildAgentPill(app, onStop = { stopAll() }, onPause = { togglePause() })
        val pill = built.root
        val height = dp(52f)
        val width = (app.resources.displayMetrics.widthPixels - dp(48f)).coerceAtMost(dp(360f))
        // Sized to the capsule and never modal: a touch outside it goes to the app below.
        val lp = WindowManager.LayoutParams(
            width,
            height,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_SECURE,
            android.graphics.PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            // Below the status bar and any camera cut-out on edge-to-edge phones.
            y = dp(56f)
        }
        try {
            wm.addView(pill, lp)
            windowManager = wm
            root = pill
            title = built.title
            detail = built.detail
            progress = built.progress
            pauseButton = built.pause
            orbView = built.orb
            // While it waits on the owner, a tap on the pill opens Axon to answer.
            pill.setOnClickListener {
                if (waitingOnOwner) {
                    app.packageManager.getLaunchIntentForPackage(app.packageName)
                        ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        ?.let { intent ->
                            runCatching { app.startActivity(intent) }.onFailure { Log.w(TAG, "open app failed", it) }
                        }
                }
            }
            params = lp
            // P6 - the pill shows whether the agent is paused, whoever paused it.
            pauseWatch = scope.launch {
                me.rerere.rikkahub.data.ai.tools.local.AgentPause.paused.collect { reason ->
                    pauseButton?.paused = reason != null
                    if (!waitingOnOwner) {
                        orbView?.state = if (reason != null) me.rerere.rikkahub.ui.overlay.OrbState.IDLE else me.rerere.rikkahub.ui.overlay.OrbState.WORKING
                    }
                    if (reason != null) {
                        title?.text = app.getString(R.string.agent_overlay_paused)
                        detail?.text = app.getString(R.string.agent_overlay_paused_detail)
                    }
                }
            }
            appInFront = androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.currentState
                .isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
            androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
            applyPresence()
            // Drops in from just above.
            if (!OverlayStyle.animationsOff(app)) {
                pill.translationY = -OverlayStyle.dp(app, 16f)
                pill.alpha = 0f
                pill.animate().translationY(0f).alpha(1f).setDuration(220).setInterpolator(DecelerateInterpolator()).start()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "addView failed", t)
        }
    }

    private fun hideInternal(app: Context) {
        val v = root ?: return
        androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        root = null
        title = null
        detail = null
        progress = null
        pauseButton = null
        orbView = null
        waitingOnOwner = false
        mainHandler.removeCallbacks(needsYouTimeout)
        pauseWatch?.cancel()
        pauseWatch = null
        params = null
        // The turn is over: nothing is left to resume.
        me.rerere.rikkahub.data.ai.tools.local.AgentPause.resume()
        val wm = windowManager ?: app.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        windowManager = null
        try {
            wm.removeViewImmediate(v)
        } catch (t: Throwable) {
            Log.w(TAG, "removeView failed", t)
        }
    }
}

/** The pill's views: the root and the parts [AgentOverlay] updates. */
internal class AgentPillViews(
    val root: FrameLayout,
    val title: TextView,
    val detail: TextView,
    val progress: ProgressLine,
    val pause: PauseButton? = null,
    val orb: me.rerere.rikkahub.ui.overlay.AxonOrbView? = null,
)

/** Builds the pill (smoked capsule, working orb, two lines, round Stop, progress hairline). */
internal fun buildAgentPill(app: Context, onPause: () -> Unit = {}, onStop: () -> Unit): AgentPillViews {
    fun dp(v: Float) = OverlayStyle.dp(app, v).roundToInt()
    val height = dp(52f)

    val orb = AxonOrbView(app).apply { state = OrbState.WORKING }
    val titleView = TextView(app).apply {
        setTextColor(OverlayStyle.TEXT_PRIMARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = OverlayStyle.inter(app)
        fontVariationSettings = OverlayStyle.weight(560)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    val detailView = TextView(app).apply {
        setTextColor(OverlayStyle.TEXT_SECONDARY)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        typeface = OverlayStyle.inter(app)
        fontVariationSettings = OverlayStyle.weight(430)
        maxLines = 1
    }
    val texts = LinearLayout(app).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        addView(titleView)
        addView(detailView)
    }
    val stop = StopButton(app).apply {
        contentDescription = app.getString(R.string.agent_overlay_stop_desc)
        setOnClickListener {
            performHapticFeedback(me.rerere.rikkahub.ui.overlay.OverlayStyle.CONFIRM_HAPTIC)
            onStop()
        }
    }
    val pause = PauseButton(app).apply {
        contentDescription = app.getString(R.string.agent_overlay_pause_desc)
        setOnClickListener {
            performHapticFeedback(me.rerere.rikkahub.ui.overlay.OverlayStyle.CONFIRM_HAPTIC)
            onPause()
        }
    }
    val row = LinearLayout(app).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(9f), 0, dp(7f), 0)
        addView(orb, LinearLayout.LayoutParams(dp(30f), dp(30f)))
        addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(10f)
            marginEnd = dp(6f)
        })
        addView(pause, LinearLayout.LayoutParams(dp(36f), dp(36f)))
        addView(stop, LinearLayout.LayoutParams(dp(36f), dp(36f)))
    }
    val line = ProgressLine(app)
    val pill = FrameLayout(app).apply {
        background = GradientDrawable().apply {
            cornerRadius = height / 2f
            setColor(OverlayStyle.SMOKE)
            setStroke(dp(1f).coerceAtLeast(1), OverlayStyle.HAIRLINE)
        }
        elevation = OverlayStyle.dp(app, 10f)
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) =
                outline.setRoundRect(0, 0, view.width, view.height, view.height / 2f)
        }
        clipToOutline = true
        addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        addView(line, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, dp(2f), Gravity.BOTTOM))
    }
    return AgentPillViews(pill, titleView, detailView, line, pause = pause, orb = orb)
}

/** P6 - a round Pause: two cream bars, or a cream triangle (Resume) while the agent is paused. */
internal class PauseButton(context: Context) : View(context) {
    var paused: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                contentDescription = context.getString(
                    if (value) R.string.agent_overlay_resume_desc else R.string.agent_overlay_pause_desc,
                )
                invalidate()
            }
        }

    private val disc = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0x1FFFFFFF }
    private val mark = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = OverlayStyle.CREAM }
    private val triangle = android.graphics.Path()

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        canvas.drawCircle(cx, cy, minOf(cx, cy), disc)
        val s = minOf(width, height) * 0.16f
        if (paused) {
            val path = triangle.apply {
                reset()
                moveTo(cx - s * 0.8f, cy - s * 1.1f)
                lineTo(cx + s * 1.1f, cy)
                lineTo(cx - s * 0.8f, cy + s * 1.1f)
                close()
            }
            canvas.drawPath(path, mark)
        } else {
            canvas.drawRect(cx - s, cy - s, cx - s * 0.3f, cy + s, mark)
            canvas.drawRect(cx + s * 0.3f, cy - s, cx + s, cy + s, mark)
        }
    }
}

/** A round Stop: a faint disc with a cream square in it. */
private class StopButton(context: Context) : View(context) {
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1FFFFFFF }
    private val square = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OverlayStyle.CREAM }
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onDraw(canvas: Canvas) {
        val c = width / 2f
        canvas.drawCircle(c, height / 2f, c * 0.92f, disc)
        val s = c * 0.36f
        rect.set(c - s, height / 2f - s, c + s, height / 2f + s)
        canvas.drawRoundRect(rect, s * 0.3f, s * 0.3f, square)
    }
}

/** The hairline of progress along the pill's bottom edge. */
internal class ProgressLine(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OverlayStyle.CLAY }
    private var fraction = 0f

    fun setFraction(value: Float) {
        fraction = value
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width * fraction, height.toFloat(), paint)
    }
}
