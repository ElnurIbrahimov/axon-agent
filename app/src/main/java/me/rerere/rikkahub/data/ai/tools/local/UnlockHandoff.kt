package me.rerere.rikkahub.data.ai.tools.local

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.delay
import me.rerere.rikkahub.R

/**
 * P9g - a task that needs the screen while the phone is locked (PIN, pattern, fingerprint) asks the
 * owner to unlock, and goes on by itself the moment they do. It used to tap at the lock screen and
 * report nothing changed.
 */
object UnlockHandoff {
    const val CHANNEL_ID = "agent_unlock"
    const val NOTIFICATION_ID = 0x5A11
    /** How long a screen action waits for the owner to unlock. */
    const val WAIT_MS = 90_000L
    private const val POLL_MS = 750L

    private fun ensureChannel(context: Context) {
        NotificationManagerCompat.from(context).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManager.IMPORTANCE_HIGH)
                .setName(context.getString(R.string.agent_unlock_channel))
                .build(),
        )
    }

    /** True when the screen is behind a secure lock the agent cannot pass. */
    fun blocked(context: Context): Boolean =
        ScreenWaker.isKeyguardLocked(context) && ScreenWaker.isKeyguardSecure(context)

    /**
     * Waits up to [waitMs] for the owner to unlock, with a notification asking for it; true at once
     * when the phone is not locked, false when it stayed locked.
     */
    @SuppressLint("MissingPermission")
    suspend fun awaitUnlock(context: Context, waitMs: Long = WAIT_MS): Boolean {
        if (!blocked(context)) return true
        val manager = NotificationManagerCompat.from(context)
        try {
            ensureChannel(context)
            manager.notify(
                NOTIFICATION_ID,
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.small_icon)
                    .setContentTitle(context.getString(R.string.agent_unlock_title))
                    .setContentText(context.getString(R.string.agent_unlock_text))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_REMINDER)
                    .setAutoCancel(true)
                    .build(),
            )
        } catch (t: Throwable) {
            Log.w("UnlockHandoff", "unlock notice not posted", t)
        }
        try {
            var waited = 0L
            while (blocked(context)) {
                if (waited >= waitMs) return false
                delay(POLL_MS)
                waited += POLL_MS
            }
            return true
        } finally {
            manager.cancel(NOTIFICATION_ID)
        }
    }
}
