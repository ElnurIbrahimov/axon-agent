package me.rerere.rikkahub.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.TileService
import me.rerere.rikkahub.ACTION_NEW_CHAT
import me.rerere.rikkahub.QuickActionGatewayActivity
import me.rerere.rikkahub.RouteActivity

/**
 * Quick settings tile: start a fresh conversation. Mirrors VoiceTileService: one tap opens
 * the app with the me.rerere.rikkahub.ACTION_NEW_CHAT flag; a locked device unlocks first (unlockAndRun).
 */
class NewChatTileService : TileService() {
    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { launch() }
        } else {
            launch()
        }
    }

    private fun launch() {
        val intent = Intent(this, QuickActionGatewayActivity::class.java).apply {
            action = me.rerere.rikkahub.ACTION_NEW_CHAT
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this,
                    4102,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }
}
