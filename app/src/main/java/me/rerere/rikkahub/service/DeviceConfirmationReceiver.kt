package me.rerere.rikkahub.service

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import me.rerere.rikkahub.web.DeviceConfirmationHub
import me.rerere.rikkahub.web.clearDeviceConfirmationNotification

/**
 * The phone-side half of device confirmation for destructive web
 * requests. The web server posts a notification; its Approve/Deny buttons broadcast here and
 * flip the in-memory confirmation the waiting browser is polling. Denying is silent and
 * final (the id becomes DENIED, the browser surfaces a refusal).
 *
 * An Approve tapped while the phone is locked is refused and the notification stays, so a
 * locked phone in someone else's hand cannot approve a delete; Deny still works locked.
 */
class DeviceConfirmationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != DeviceConfirmationHub.ACTION) return
        val id = intent.getStringExtra(DeviceConfirmationHub.EXTRA_ID)
            ?.takeIf { it.isNotBlank() }
            ?: return
        val approve = intent.getBooleanExtra(DeviceConfirmationHub.EXTRA_APPROVE, false)
        if (approve) {
            val km = context.getSystemService(KeyguardManager::class.java)
            if (km == null || km.isKeyguardLocked || km.isDeviceLocked) {
                Log.w(TAG, "device confirmation approve refused while the phone is locked")
                return
            }
            DeviceConfirmationHub.gate.approve(id)
        } else {
            DeviceConfirmationHub.gate.deny(id)
        }
        clearDeviceConfirmationNotification(context, id)
    }

    private companion object {
        const val TAG = "DeviceConfirmation"
    }
}
