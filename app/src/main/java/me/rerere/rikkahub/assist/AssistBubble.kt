package me.rerere.rikkahub.assist

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.service.voice.VoiceInteractionSession
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.activity.AssistActivity
import me.rerere.rikkahub.ui.overlay.FloatingOrb
import me.rerere.rikkahub.ui.overlay.OrbState
import kotlin.uuid.Uuid

private const val TAG = "AxonAssistBubble"
private const val PREFS = "assist_ui"
private const val KEY_BAR_FRACTION = "bar_fraction"

/** How long the tick stays on the bubble after its answer is written. */
private const val DONE_TICK_MS = 4_000L

/** Where the bar sits (0 = top, 1 = bottom of the free space) and where the bubble rests. */
internal object AssistUiPrefs {
    fun barFraction(context: Context): Float =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_BAR_FRACTION, 1f).coerceIn(0f, 1f)

    fun setBarFraction(context: Context, fraction: Float) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putFloat(KEY_BAR_FRACTION, fraction.coerceIn(0f, 1f)) }
}

/**
 * The shrunk assistant: the Axon orb over other apps (needs "Display over other apps"). Its
 * ring runs while the answer it holds is still being written and shows a tick when it is
 * ready. Drag it anywhere, it settles on the nearer edge; drop it on the target that rises at
 * the bottom to send it away; tap it to open the bar again with a fresh read of the screen.
 */
@SuppressLint("StaticFieldLeak")
object AssistBubble {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null

    private var appContext: Context? = null

    private val orb = FloatingOrb(
        prefsName = "assist_orb_ui",
        defaultYFraction = 0.6f,
        onTap = {
            appContext?.let { app ->
                hide(app)
                AssistLauncher.open(app, continueThread = true)
            }
        },
        onDismiss = {
            watch?.cancel()
            _holding.value = null
            AssistThread.clear()
        },
    )

    fun canShow(context: Context): Boolean = Settings.canDrawOverlays(context)

    val isShowing: Boolean get() = orb.isShowing

    private val _holding = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** The chat the bubble shows while it is up (the reply bubble leaves that chat alone). */
    val holding: kotlinx.coroutines.flow.StateFlow<String?> = _holding

    fun show(context: Context) {
        val app = context.applicationContext
        appContext = app
        val view = orb.show(app, app.getString(R.string.assist_bubble_desc)) ?: return
        _holding.value = AssistThread.current()
        watch?.cancel()
        val id = AssistThread.current()?.let { raw ->
            runCatching { Uuid.parse(raw) }.onFailure { Log.w(TAG, "bad bubble chat id", it) }.getOrNull()
        } ?: return
        val chatService = runCatching { org.koin.core.context.GlobalContext.get().get<ChatService>() }
            .onFailure { Log.w(TAG, "chat service unavailable", it) }
            .getOrNull() ?: return
        // The ring follows the answer this bubble holds: running while it writes, a tick after.
        watch = scope.launch {
            var wasWriting = false
            chatService.getGenerationJobStateFlow(id).collect { job ->
                val writing = job != null
                when {
                    writing -> view.state = OrbState.WORKING
                    wasWriting -> {
                        view.state = OrbState.DONE
                        launch {
                            delay(DONE_TICK_MS)
                            if (view.state == OrbState.DONE) view.state = OrbState.IDLE
                        }
                    }
                    else -> view.state = OrbState.IDLE
                }
                wasWriting = writing
            }
        }
    }

    fun hide(context: Context) {
        watch?.cancel()
        watch = null
        _holding.value = null
        orb.hide(context)
    }
}

/**
 * Opens the assistant bar. Through the running digital-assistant service when there is one,
 * so the system hands over the screen being looked at (text and screenshot), exactly as the
 * side button does; otherwise the bar opens without screen context.
 */
object AssistLauncher {
    fun open(context: Context, continueThread: Boolean) {
        AssistThread.resumeNext = continueThread
        val service = RikkaAssistService.running
        if (service != null) {
            val shown = runCatching {
                service.showSession(Bundle(), VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
            }.onFailure { Log.w(TAG, "assist showSession failed", it) }.isSuccess
            if (shown) return
        }
        AssistContextHolder.reset()
        runCatching {
            context.startActivity(Intent(context, AssistActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { Log.w(TAG, "assist bar launch failed", it) }
    }
}

/**
 * The conversation the bubble belongs to. Reopening from the bubble continues it (within
 * [CONTINUE_WINDOW_MS]); the side button and the bar's "new" button start fresh.
 */
object AssistThread {
    const val CONTINUE_WINDOW_MS = 30 * 60 * 1000L

    @Volatile var resumeNext: Boolean = false
    @Volatile private var conversationId: String? = null
    @Volatile private var touchedAtMs: Long = 0L

    fun touch(id: String, nowMs: Long = System.currentTimeMillis()) {
        conversationId = id
        touchedAtMs = nowMs
    }

    fun clear() {
        conversationId = null
        touchedAtMs = 0L
    }

    /** The conversation the bubble holds, if any. */
    fun current(): String? = conversationId

    /** The conversation to show when the bar opens; consumes the "opened from the bubble" flag. */
    fun takeForOpen(nowMs: Long = System.currentTimeMillis()): String? {
        val resume = resumeNext
        resumeNext = false
        return continuing(resume, conversationId, touchedAtMs, nowMs)
    }

    internal fun continuing(resume: Boolean, id: String?, touchedAtMs: Long, nowMs: Long): String? =
        id?.takeIf { resume && nowMs - touchedAtMs in 0..CONTINUE_WINDOW_MS }
}
