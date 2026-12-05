package me.rerere.rikkahub.assist

import android.content.Intent
import android.service.voice.VoiceInteractionService
import android.util.Log
import me.rerere.rikkahub.ui.activity.AssistActivity

/**
 * A1 (SOTA round) - top-level voice-interaction service. Being selected in
 * Settings -> Default apps -> Digital assistant app is what makes the assist gesture reach
 * this app: the system keeps this service bound and routes assist invocations to
 * [RikkaAssistSessionService]. No hotword by design (CAPTURE_AUDIO_HOTWORD is a system
 * pre-grant); the service is inert until invoked, so it costs nothing while running.
 */
class RikkaAssistService : VoiceInteractionService() {

    override fun onReady() {
        super.onReady()
        running = this
        Log.i(TAG, "assist service ready")
    }

    override fun onShutdown() {
        super.onShutdown()
        if (running === this) running = null
        Log.i(TAG, "assist service shutdown")
    }

    /**
     * Full-protocol round - interaction_service.xml advertises
     * supportsLaunchVoiceAssistFromKeyguard=true, but without this override the platform
     * default is a no-op: the lock-screen assist affordance silently did nothing. The
     * platform contract requires starting an activity that shows over the keyguard;
     * AssistActivity opts itself in (setShowWhenLocked) and this plain start is the
     * documented pattern (background-activity limits exempt the assist path).
     */
    override fun onLaunchVoiceAssistFromKeyguard() {
        super.onLaunchVoiceAssistFromKeyguard()
        Log.i(TAG, "assist invoked from keyguard")
        // Follow-up (found on-device) - the platform capture over an occluded keyguard
        // can contain the LAST FOREGROUND APP (windows behind the occluding panel render
        // normally), so the locked device's content must never reach the panel: drop
        // whatever an earlier in-process session left, and tell the panel it is in
        // keyguard mode so it suppresses context and draws opaque.
        AssistContextHolder.reset()
        val intent = Intent(this, AssistActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(AssistActivity.EXTRA_FROM_KEYGUARD, true)
        runCatching { startActivity(intent) }
            .onFailure { Log.w(TAG, "keyguard assist launch failed", it) }
    }

    companion object {
        private const val TAG = "AxonAssist"

        /** The bound service while Axon is the digital assistant; the bubble opens sessions through it. */
        @Volatile
        var running: RikkaAssistService? = null
            private set
    }
}
