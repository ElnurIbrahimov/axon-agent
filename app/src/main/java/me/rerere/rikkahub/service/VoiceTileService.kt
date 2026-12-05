package me.rerere.rikkahub.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.TileService
import me.rerere.rikkahub.ACTION_VOICE
import me.rerere.rikkahub.QuickActionGatewayActivity
import me.rerere.rikkahub.RouteActivity

/**
 * Wire-up round - quick settings tile: one tap opens the app and starts a voice session on
 * the active conversation. On a locked device the tile unlocks first (unlockAndRun); the
 * activity launch itself carries the ACTION_VOICE flag consumed by the chat screen.
 */
class VoiceTileService : TileService() {
    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { startVoice() }
        } else {
            startVoice()
        }
    }

    private fun startVoice() {
        val intent = Intent(this, QuickActionGatewayActivity::class.java).apply {
            action = ACTION_VOICE
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this,
                    REQUEST_VOICE_TILE,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(intent)
        }
    }

    companion object {
        internal const val REQUEST_VOICE_TILE = 4101
    }
}
