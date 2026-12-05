package me.rerere.asr.providers

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import java.util.Locale

/**
 * Free dictation with the phone's own speech recognizer: no key, no provider to set up. It is
 * what the composer mic uses when no cloud speech provider is configured (the mic used to be
 * missing until one was). One utterance per start, partial results stream into the composer.
 * SpeechRecognizer must be created and driven on the main thread.
 */
class OnDeviceASRController(
    private val context: Context,
    /** BCP-47 tag the recognizer listens in ([me.rerere.asr.MicLanguage.onDeviceTag]); the phone's by default. */
    private val languageTag: String = Locale.getDefault().toLanguageTag(),
) : ASRController {

    private val main = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(ASRState(isAvailable = SpeechRecognizer.isRecognitionAvailable(context)))
    override val state: StateFlow<ASRState> = _state.asStateFlow()

    private var recognizer: SpeechRecognizer? = null

    override fun start(onTranscriptChange: (String) -> Unit) {
        main.post {
            if (recognizer != null) return@post
            val rec = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = rec
            _state.update { it.copy(status = ASRStatus.Connecting, transcript = "", errorMessage = null, amplitudes = emptyList()) }
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _state.update { it.copy(status = ASRStatus.Listening) }
                }

                override fun onRmsChanged(rmsdB: Float) {
                    val level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    _state.update { it.copy(amplitudes = (it.amplitudes + level).takeLast(AMPLITUDE_WINDOW)) }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    bestText(partialResults)?.let { text ->
                        _state.update { it.copy(transcript = text) }
                        onTranscriptChange(text)
                    }
                }

                override fun onResults(results: Bundle?) {
                    bestText(results)?.let { text ->
                        _state.update { it.copy(transcript = text) }
                        onTranscriptChange(text)
                    }
                    finish()
                }

                override fun onError(error: Int) {
                    // Silence or nothing understood just ends the turn; the rest is shown.
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        finish()
                    } else {
                        finish()
                        _state.update {
                            it.copy(status = ASRStatus.Error, errorMessage = errorText(error), errorNonce = it.errorNonce + 1)
                        }
                    }
                }

                override fun onEndOfSpeech() {
                    _state.update { it.copy(status = ASRStatus.Stopping) }
                }

                override fun onBeginningOfSpeech() = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            rec.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                },
            )
        }
    }

    /** Ends the utterance; the final result still arrives and is delivered. */
    override fun stop() {
        main.post {
            val rec = recognizer ?: return@post
            _state.update { it.copy(status = ASRStatus.Stopping) }
            rec.stopListening()
        }
    }

    override fun dispose() {
        main.post { finish() }
    }

    private fun finish() {
        recognizer?.destroy()
        recognizer = null
        _state.update { it.copy(status = ASRStatus.Idle, amplitudes = emptyList()) }
    }

    private fun bestText(bundle: Bundle?): String? =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }

    private fun errorText(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Microphone error"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is needed"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "The phone's speech recognizer needs a connection for this language"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The speech recognizer is busy; try again"
        else -> "Speech recognition failed ($error)"
    }

    private companion object {
        const val AMPLITUDE_WINDOW = 24
    }
}
