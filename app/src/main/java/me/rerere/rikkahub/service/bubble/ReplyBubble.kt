package me.rerere.rikkahub.service.bubble

import android.content.Context
import android.provider.Settings
import android.util.Log
import androidx.core.net.toUri
import me.rerere.rikkahub.R
import me.rerere.rikkahub.ui.overlay.FloatingOrb
import me.rerere.rikkahub.ui.overlay.OrbState

private const val TAG = "ReplyBubble"

/** The orb state that shows a bubble's reply. */
internal fun BubbleState.orbState(): OrbState = when (this) {
    BubbleState.WRITING -> OrbState.WORKING
    BubbleState.NEEDS_YOU -> OrbState.NEEDS_YOU
    BubbleState.FAILED -> OrbState.FAILED
    BubbleState.DONE -> OrbState.DONE
}

/**
 * The floating reply bubble over other apps: the Axon orb, its ring running while the reply
 * writes, amber while a step waits for the owner's OK, red when the reply failed, a tick when
 * it is ready; "+N" when other chats are writing too. Drag and drop-to-dismiss come from
 * [FloatingOrb]; tap it to read the reply and answer.
 */
internal object ReplyBubble {
    private var shownFor: BubbleView.Shown? = null
    private var tap: ((BubbleView.Shown) -> Unit)? = null
    private var dismiss: ((BubbleView.Shown) -> Unit)? = null

    private val orb = FloatingOrb(
        prefsName = "reply_bubble_ui",
        defaultYFraction = 0.45f,
        onTap = { shownFor?.let { shown -> tap?.invoke(shown) } },
        onDismiss = {
            val shown = shownFor
            shownFor = null
            if (shown != null) dismiss?.invoke(shown)
        },
    )

    fun canShow(context: Context): Boolean = Settings.canDrawOverlays(context)

    /** Shows (or updates) the bubble; [onTap] and [onDismiss] get the bubble's chat. */
    fun show(
        context: Context,
        view: BubbleView.Shown,
        onTap: (BubbleView.Shown) -> Unit,
        onDismiss: (BubbleView.Shown) -> Unit,
    ) {
        val app = context.applicationContext
        if (!canShow(app)) return
        shownFor = view
        tap = onTap
        dismiss = onDismiss
        val orbView = orb.view ?: orb.show(app, describe(app, view.state)) ?: return
        orbView.state = view.state.orbState()
        orbView.badge = if (view.more > 0) "+${view.more}" else null
        orbView.contentDescription = describe(app, view.state)
    }

    private fun describe(app: Context, state: BubbleState): String = app.getString(
        when (state) {
            BubbleState.WRITING -> R.string.reply_bubble_writing
            BubbleState.NEEDS_YOU -> R.string.reply_bubble_needs_you
            BubbleState.FAILED -> R.string.reply_bubble_failed
            BubbleState.DONE -> R.string.reply_bubble_done
        },
    )

    fun hide(context: Context) {
        shownFor = null
        orb.hide(context)
    }
}

/** Opens the system screen for "display over other apps" when it is not granted yet. */
internal fun requestOverlayPermission(context: Context) {
    if (Settings.canDrawOverlays(context)) return
    runCatching {
        context.startActivity(
            android.content.Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                "package:${context.packageName}".toUri(),
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.onFailure { Log.w(TAG, "overlay permission screen failed", it) }
}
