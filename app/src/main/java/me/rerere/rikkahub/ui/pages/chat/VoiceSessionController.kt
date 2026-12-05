package me.rerere.rikkahub.ui.pages.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import me.rerere.asr.ASRController
import me.rerere.asr.ASRStatus
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.MessageQueuePausedException

/** ASR transport failures retry this many times (fast backoff) before the
 *  session surfaces the Error phase; ~0.2/0.4/0.6 s keeps a hiccup invisible. */
private const val MAX_ASR_RETRIES = 3

/** How often the silence clock checks whether the assistant is busy. */
private const val SILENCE_POLL_MS = 250L

/** Internal signal: the user was simply silent for the window. */
private class SilenceNudge : Exception("silence timeout")

enum class VoicePhase { Off, Connecting, Listening, Transcribing, Speaking, Error }

/**
 * streaming-TTS hooks for the voice session: enqueue a completed sentence
 * without waiting for playback (the FIRST sentence of each reply flushes the previous
 * queue), report whether the queue is still speaking (drives the Speaking phase and
 * barge-in), and stop + clear it.
 */
class StreamingTts(
    val beginReply: () -> Unit = {},
    val speakSentence: (String) -> Unit,
    val isSpeaking: () -> Boolean,
    val stop: () -> Unit,
)

data class VoiceSessionState(
    val phase: VoicePhase = VoicePhase.Off,
    val transcript: String = "",
    val error: String? = null,
    val pendingReplies: Int = 0,
    /** One-shot user notice (TTS degraded / silence nudge); the UI
     *  shows it and calls [VoiceSessionController.clearNotice]. */
    val notice: String? = null,
) {
    val isActive: Boolean get() = phase != VoicePhase.Off && phase != VoicePhase.Error
}

/** Capture and generation run independently. Only TTS owns an exclusive microphone pause. */
class VoiceSessionController(
    private val scope: CoroutineScope,
    private val getString: (Int) -> String,
    private val enqueueMessage: (String) -> Deferred<String?>,
) {
    private val mutableState = MutableStateFlow(VoiceSessionState())
    val state = mutableState.asStateFlow()
    private var job: Job? = null

    /** The in-flight sentence feeder of the current reply (barge-in
     *  cancels it so a stopped playback does not resume mid-answer). */
    @Volatile
    private var activeReplyFeeder: Job? = null

    /** The streaming-TTS handle of the current reply, so the UI
     *  interrupt can stop playback AND cancel the feeder (stopping playback alone left
     *  the feeder enqueueing later sentences into a stopped engine). */
    @Volatile
    private var currentStreamTts: StreamingTts? = null

    /** Set when the user talked over the answer (or pressed
     *  interrupt): the post-completion tail flush is suppressed so a stopped answer
     *  cannot resume via the authoritative-final-text path. */
    private val bargedIn = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * A pending tool approval turns utterances into decisions: the owner
     * (VoiceMode) installs a handler that answers "approve"/"deny" and returns true when
     * an utterance was consumed as a decision. Null / false falls through to the normal
     * message enqueue. Best-effort: a throwing handler never drops the utterance.
     */
    @Volatile
    var utteranceInterceptor: (suspend (String) -> Boolean)? = null

    /** How long silence may last before the session nudges. Test seam. */
    @Volatile
    internal var listenSilenceTimeoutMs: Long = 120_000L

    private sealed interface Event {
        data class Utterance(val text: String) : Event
        data class Reply(val text: String?, val alreadySpoken: Boolean = false) : Event
        data class Failed(val error: Exception, val fromCapture: Boolean = false) : Event
    }

    fun start(
        createAsr: () -> ASRController,
        speak: (suspend (String) -> Unit)?,
        stopSpeaking: () -> Unit,
        /** When provided (with [liveReplyText]), replies are spoken
         *  sentence-by-sentence WHILE they generate instead of after completion. */
        streamTts: StreamingTts? = null,
        /** Observer of the in-flight assistant text for the current turn. */
        liveReplyText: (() -> String?)? = null,
    ) {
        if (job?.isCompleted == false) return
        mutableState.value = VoiceSessionState(VoicePhase.Connecting)
        job = scope.launch {
            try {
                stopSpeaking()
                delay(200)
                runSession(createAsr, speak, streamTts, liveReplyText)
            } catch (e: Exception) {
                if (e is CancellationException && !currentCoroutineContext().isActive) throw e
                mutableState.update {
                    it.copy(
                        phase = VoicePhase.Error,
                        error = when (e) {
                            is TimeoutCancellationException -> getString(R.string.chat_page_voice_timed_out)
                            is MessageQueuePausedException -> getString(R.string.chat_page_voice_queue_paused)
                            else -> e.message ?: getString(R.string.chat_page_voice_failed)
                        },
                    )
                }
            } finally {
                stopSpeaking()
            }
        }
    }

    private suspend fun runSession(
        createAsr: () -> ASRController,
        speak: (suspend (String) -> Unit)?,
        streamTts: StreamingTts? = null,
        liveReplyText: (() -> String?)? = null,
    ) = coroutineScope {
        val events = Channel<Event>(Channel.UNLIMITED)
        val submitted = Channel<Deferred<String?>>(Channel.UNLIMITED)
        val replies = ArrayDeque<String>()
        var asr: ASRController? = null
        var capture: Job? = null
        // Consecutive capture failures; a successful utterance resets it.
        var asrRetries = 0

        // Await replies in submission order, without blocking capture. Queue removal returns null.
        // With streaming TTS the wait doubles as the speech feed: completed
        // sentences are enqueued while the reply still generates.
        launch {
            try {
                for (reply in submitted) {
                    if (streamTts != null && liveReplyText != null) {
                        val finalText = streamReplyWhileGenerating(reply, streamTts, liveReplyText)
                        events.send(Event.Reply(finalText, alreadySpoken = true))
                    } else {
                        events.send(Event.Reply(reply.await()))
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException && !isActive) throw e
                events.send(Event.Failed(e))
            }
        }

        // Barge-in: the mic stays open while the assistant streams speech
        // (AEC on the voice-communication capture path keeps its own voice out); a new
        // server-VAD turn starting while the queue still speaks means the user talked over
        // it - stop playback AND the sentence feeder so a stopped answer cannot resume.
        val bargeInWatcher = if (streamTts != null) launch {
            while (isActive) {
                delay(150)
                val turnInFlight = asr?.state?.value?.voiceTurn?.itemId != null
                if (turnInFlight && streamTts.isSpeaking()) {
                    bargedIn.set(true)
                    activeReplyFeeder?.cancel()
                    activeReplyFeeder = null
                    streamTts.stop()
                }
                mutableState.update { current ->
                    when {
                        streamTts.isSpeaking() -> current.copy(phase = VoicePhase.Speaking)
                        current.phase == VoicePhase.Speaking -> current.copy(phase = VoicePhase.Listening)
                        else -> current
                    }
                }
            }
        } else null

        try {
            while (isActive) {
                // Finish any sentence already in progress before giving TTS the microphone pause.
                if (speak != null && replies.isNotEmpty() && asr?.state?.value?.voiceTurn?.itemId == null) {
                    capture?.cancelAndJoin()
                    capture = null
                    asr = null
                    mutableState.update { it.copy(phase = VoicePhase.Speaking) }
                    // A TTS failure degrades this turn only ("it's in the
                    // chat"); the session keeps running.
                    runCatching { speak(replies.removeFirst()) }.onFailure { noteTtsFailure() }
                    delay(300) // Let the loudspeaker's tail decay before opening the microphone.
                    continue
                }
                if (capture == null) {
                    mutableState.update { it.copy(phase = VoicePhase.Connecting, transcript = "") }
                    val recorder = createAsr()
                    asr = recorder
                    capture = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            events.send(Event.Utterance(listen(recorder) {
                                mutableState.value.pendingReplies > 0 || streamTts?.isSpeaking() == true
                            }))
                        } catch (e: Exception) {
                            if (e is CancellationException && !isActive) throw e
                            events.send(Event.Failed(e, fromCapture = true))
                        }
                    }
                }
                when (val event = events.receive()) {
                    is Event.Utterance -> {
                        capture?.join()
                        capture = null
                        asr = null
                        asrRetries = 0
                        if (event.text.isNotBlank()) {
                            // Approval decisions are consumed here and
                            // never enqueued as chat messages.
                            val handled = runCatching { utteranceInterceptor?.invoke(event.text) }
                                .getOrNull() == true
                            if (handled) {
                                mutableState.update { it.copy(transcript = event.text) }
                            } else {
                                val reply = enqueueMessage(event.text)
                                mutableState.update { it.copy(transcript = event.text, pendingReplies = it.pendingReplies + 1) }
                                submitted.send(reply)
                            }
                        }
                    }
                    is Event.Reply -> {
                        mutableState.update { it.copy(pendingReplies = (it.pendingReplies - 1).coerceAtLeast(0)) }
                        // A streamed reply was already spoken sentence by
                        // sentence; only the legacy path queues the whole text here.
                        event.text?.takeIf { speak != null && !event.alreadySpoken && it.isNotBlank() }
                            ?.let { replies.addLast(it) }
                    }
                    is Event.Failed -> {
                        // A silence timeout keeps the session alive: it does
                        // not consume the failure budget, it reconnects and nudges.
                        if (event.fromCapture && event.error is SilenceNudge) {
                            asrRetries = 0
                            mutableState.update {
                                it.copy(
                                    phase = VoicePhase.Connecting,
                                    transcript = "",
                                    notice = getString(R.string.chat_page_voice_silence_nudge),
                                )
                            }
                            capture = null
                            asr = null
                            delay(150)
                            continue
                        }
                        // An ASR transport hiccup (socket blip, brief
                        // network drop) reconnects with fast backoff instead of ending the
                        // conversation; a persistent failure still surfaces as Error below.
                        if (event.fromCapture && asrRetries < MAX_ASR_RETRIES) {
                            asrRetries++
                            mutableState.update { it.copy(phase = VoicePhase.Connecting, transcript = "") }
                            delay(200L * asrRetries)
                            capture = null
                            asr = null
                            continue
                        }
                        throw event.error
                    }
                }
            }
        } finally {
            capture?.cancel()
            bargeInWatcher?.cancel()
            activeReplyFeeder?.cancel()
            // Submitted messages belong to the chat queue; leaving voice mode only detaches observers.
            submitted.close()
        }
    }

    /**
     * Speak the reply WHILE it generates: poll the in-flight assistant
     * text, feed deltas through the sentence splitter (rewrite-safe), and enqueue the
     * completed sentences. Returns the authoritative final text; the completion path
     * flushes whatever the poller had not seen yet.
     */
    private suspend fun CoroutineScope.streamReplyWhileGenerating(
        reply: Deferred<String?>,
        streamTts: StreamingTts,
        liveReplyText: () -> String?,
    ): String? {
        val streamer = TtsSentenceStreamer()
        var fed = ""
        // A fresh reply starts un-barged, and the UI interrupt can
        // reach this reply's playback handle.
        bargedIn.set(false)
        currentStreamTts = streamTts
        // Speak failures degrade the turn; a throwing sentence must not
        // cancel the feeder (which would cancel the whole session scope).
        val safeSpeak: (String) -> Unit = { sentence ->
            runCatching { streamTts.speakSentence(sentence) }.onFailure { noteTtsFailure() }
        }
        streamTts.beginReply()
        val feeder = launch {
            while (isActive) {
                val text = liveReplyText().orEmpty()
                if (text.isNotBlank()) {
                    if (!text.startsWith(fed)) {
                        // A rewrite (regenerate / failover reset) - restart the splitter.
                        streamer.reset()
                        fed = ""
                    }
                    val delta = text.substring(fed.length)
                    if (delta.isNotEmpty()) {
                        fed = text
                        for (sentence in streamer.feedDelta(delta)) {
                            safeSpeak(sentence)
                        }
                    }
                }
                delay(200)
            }
        }
        activeReplyFeeder = feeder
        val finalText = try {
            reply.await()
        } finally {
            feeder.cancelAndJoin()
            if (activeReplyFeeder === feeder) activeReplyFeeder = null
            if (currentStreamTts === streamTts) currentStreamTts = null
        }
        val authoritative = finalText.orEmpty()
        // Barge-in / UI interrupt tears the feeder down; the tail
        // flush must not resurrect the answer the user stopped.
        val suppressed = bargedIn.getAndSet(false)
        if (!suppressed && authoritative.isNotBlank()) {
            val delta = if (authoritative.startsWith(fed)) {
                authoritative.substring(fed.length)
            } else {
                streamer.reset()
                authoritative
            }
            for (sentence in streamer.feedDelta(delta)) {
                safeSpeak(sentence)
            }
            for (sentence in streamer.finish()) {
                safeSpeak(sentence)
            }
        }
        return finalText
    }

    private suspend fun listen(asr: ASRController, assistantBusy: () -> Boolean): String {
        try {
            asr.start {}
            withTimeout(15_000) {
                asr.state.first {
                    check(it.errorMessage == null) { it.errorMessage.orEmpty() }
                    it.status != ASRStatus.Connecting
                }.also { check(it.status == ASRStatus.Listening || it.voiceTurn.isComplete) { "Unable to start speech recognition" } }
            }
            val ended = coroutineScope {
                // Silence is not an error: the session reconnects and nudges. It only counts
                // while the assistant is idle; reconnecting mid-answer took the audio focus
                // and froze the spoken reply.
                val silence = launch {
                    awaitQuietWindow(assistantBusy)
                    throw SilenceNudge()
                }
                try {
                    asr.state.onEach {
                        check(it.errorMessage == null) { it.errorMessage.orEmpty() }
                        check(it.status == ASRStatus.Listening || it.voiceTurn.isComplete) { "Speech recognition disconnected" }
                        mutableState.update { current -> current.copy(phase = VoicePhase.Listening, transcript = it.transcript) }
                    }.first { it.voiceTurn.speechEnded }
                } finally {
                    silence.cancel()
                }
            }
            asr.pauseCapture()
            mutableState.update { it.copy(phase = VoicePhase.Transcribing, transcript = ended.transcript) }
            return try {
                withTimeout(15_000) {
                    asr.state.first {
                        check(it.errorMessage == null) { it.errorMessage.orEmpty() }
                        check(it.voiceTurn.isComplete || it.status == ASRStatus.Listening) {
                            "Speech recognition disconnected before the final transcript was received"
                        }
                        it.voiceTurn.isComplete
                    }.voiceTurn.finalText.orEmpty()
                }
            } catch (e: TimeoutCancellationException) {
                // Softer classification: a slow final transcript
                // degrades to the last partial the user already spoke instead of
                // aborting the whole turn (which consumed an ASR retry).
                ended.transcript
            }
        } finally {
            asr.dispose()
        }
    }

    /** Returns once [listenSilenceTimeoutMs] has passed with [assistantBusy] false throughout;
     *  any busy check (a reply pending or being spoken) restarts the window. */
    private suspend fun awaitQuietWindow(assistantBusy: () -> Boolean) {
        var quietMs = 0L
        while (quietMs < listenSilenceTimeoutMs) {
            val step = minOf(SILENCE_POLL_MS, listenSilenceTimeoutMs - quietMs)
            delay(step)
            quietMs = if (assistantBusy()) 0L else quietMs + step
        }
    }

    /** Per-turn TTS degradation notice (the reply is already in the chat). */
    private fun noteTtsFailure() {
        mutableState.update { it.copy(notice = getString(R.string.chat_page_voice_tts_degraded)) }
    }

    /** The UI acknowledges a notice after showing it. */
    fun clearNotice() {
        mutableState.update { it.copy(notice = null) }
    }

    fun stop() {
        job?.cancel()
        mutableState.value = VoiceSessionState()
    }

    /**
     * UI interrupt (VoiceModeRow stop-circle): the same teardown as
     * the mic barge-in watcher - suppress the tail flush, cancel the sentence feeder,
     * stop playback. The session loop unblocks and reopens the mic.
     */
    fun interruptSpeaking() {
        bargedIn.set(true)
        activeReplyFeeder?.cancel()
        activeReplyFeeder = null
        currentStreamTts?.stop()
    }
}
