package me.rerere.rikkahub

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import me.rerere.rikkahub.ui.activity.ShortcutHandlerActivity

/** The launcher's camera shortcut, through the gateway (res/xml/shortcuts.xml). */
const val ACTION_CAMERA_SHORTCUT = "me.rerere.rikkahub.action.CAMERA_SHORTCUT"

/**
 * Non-exported trampoline for own-surface quick actions. The QS tiles, the widget's voice
 * button and the launcher's static shortcuts target this activity (directly or via
 * PendingIntent); because it is non-exported, only our own starts, our own PendingIntents and
 * the launcher starting one of our shortcuts (which runs as this app) can reach it, and it runs
 * in OUR process - so it can arm [QuickActionHandoff] and forward to [RouteActivity] with the
 * nonce. A PendingIntent started by another app (launcher, SystemUI) still lands here:
 * PendingIntent sends execute with the creator's identity.
 *
 * Below Android 14 a plain start names no caller at all, so a static shortcut that went straight
 * to the exported RouteActivity was refused as a stranger's on Android 8-13.
 */
class QuickActionGatewayActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = intent.action
        if (action != null) {
            val target = if (action == ACTION_CAMERA_SHORTCUT) ShortcutHandlerActivity::class.java else RouteActivity::class.java
            val forwarded = Intent(this, target)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .setAction(action)
                .putExtras(intent)
                .putExtra(QuickActionHandoff.EXTRA_NONCE, QuickActionHandoff.arm(action))
            startActivity(forwarded)
        }
        finish()
    }
}
