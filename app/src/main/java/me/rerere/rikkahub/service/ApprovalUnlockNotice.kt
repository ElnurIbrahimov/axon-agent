package me.rerere.rikkahub.service

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.delay
import me.rerere.rikkahub.R

/*
 * Approve and Deny from a notification on a locked phone. Approve never grants from the lock
 * screen: Android 12 and later ask for the unlock before they deliver the tap (every Approve action
 * sets setAuthenticationRequired), and an Approve that still arrives locked (older Android) is
 * answered with postUnlockToApproveNotice instead of nothing. Deny grants nothing, so it goes
 * through locked.
 */

/** How long an Approve waits for the keyguard to go before it is refused ([awaitUnlocked]). */
internal const val UNLOCK_GRACE_MS = 1_500L

/**
 * Android 12+ delivers an unlock-gated Approve the moment the unlock succeeds, a little before the
 * keyguard reports itself gone, so a check right away refused a real unlock. Waits up to [graceMs]
 * for [locked] to clear; false when the phone is still locked.
 */
internal suspend fun awaitUnlocked(graceMs: Long = UNLOCK_GRACE_MS, stepMs: Long = 100L, locked: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + graceMs * 1_000_000
    while (locked()) {
        if (System.nanoTime() >= deadline) return false
        delay(stepMs)
    }
    return true
}

internal const val UNLOCK_TO_APPROVE_NOTIFICATION_ID = 0x5A12

/** Tells him, on the approval's own [channelId], that Approve needs the phone unlocked. */
@SuppressLint("MissingPermission")
internal fun postUnlockToApproveNotice(context: Context, channelId: String) {
    try {
        NotificationManagerCompat.from(context).notify(
            UNLOCK_TO_APPROVE_NOTIFICATION_ID,
            NotificationCompat.Builder(context, channelId)
                .setSmallIcon(R.drawable.small_icon)
                .setContentTitle(context.getString(R.string.approval_unlock_title))
                .setContentText(context.getString(R.string.approval_unlock_text))
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setAutoCancel(true)
                .setTimeoutAfter(UNLOCK_NOTICE_TIMEOUT_MS)
                .build(),
        )
    } catch (e: RuntimeException) {
        // A blocked channel or a missing notification permission: the Approve stays refused either way.
        Log.w("ApprovalUnlock", "unlock-to-approve notice not posted", e)
    }
}

private const val UNLOCK_NOTICE_TIMEOUT_MS = 2 * 60_000L
