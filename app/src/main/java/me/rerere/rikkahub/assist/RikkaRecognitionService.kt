package me.rerere.rikkahub.assist

import android.content.Intent
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/**
 * A1 (SOTA round) - the assistant role's second required service.
 *
 * The platform's VoiceInteractionServiceInfo rejects a VoiceInteractionService whose
 * interaction XML has no recognitionService ("No recognitionService specified"), which
 * silently removes the app from the Digital assistant app picker - the exact failure the
 * first device test of this round surfaced.
 *
 * RikkaHub's panel never routes audio through the framework RecognizerIntent pipeline (it
 * uses the app's own multi-provider ASR stack), so this service is intentionally minimal:
 * it answers "not available" instead of pretending to record.
 */
class RikkaRecognitionService : RecognitionService() {

    override fun onStartListening(intent: Intent, listener: Callback) {
        // No framework recognizer session is ever opened by this app; answer honestly.
        listener.error(SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onStopListening(listener: Callback) = Unit

    override fun onCancel(listener: Callback) = Unit
}
