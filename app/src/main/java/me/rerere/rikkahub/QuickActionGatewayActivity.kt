package me.rerere.rikkahub

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Non-exported trampoline for own-surface quick actions. The QS tiles
 * and the widget's voice button target this activity (directly or via PendingIntent);
 * because it is non-exported, only our own starts and our own PendingIntents can reach
 * it, and it runs in OUR process - so it can arm [QuickActionHandoff] and forward to
 * [RouteActivity] with the nonce. A PendingIntent started by another app (launcher,
 * SystemUI) still lands here: PendingIntent sends execute with the creator's identity.
 */
class QuickActionGatewayActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = intent.action
        if (action != null) {
            val forwarded = Intent(this, RouteActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .setAction(action)
                .putExtras(intent)
                .putExtra(QuickActionHandoff.EXTRA_NONCE, QuickActionHandoff.arm(action))
            startActivity(forwarded)
        }
        finish()
    }
}
