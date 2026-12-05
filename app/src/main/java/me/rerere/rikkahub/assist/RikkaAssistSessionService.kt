package me.rerere.rikkahub.assist

import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/**
 * A1 (SOTA round) - creates one [RikkaAssistSession] per assist invocation. The system
 * binds this service (BIND_VOICE_INTERACTION) after the user selects RikkaHub as the
 * digital assistant; nothing here runs otherwise.
 */
class RikkaAssistSessionService : VoiceInteractionSessionService() {

    override fun onNewSession(args: Bundle?): VoiceInteractionSession = RikkaAssistSession(this)
}
