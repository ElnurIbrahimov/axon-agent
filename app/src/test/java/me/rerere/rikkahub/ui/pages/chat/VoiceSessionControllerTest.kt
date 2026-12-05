package me.rerere.rikkahub.ui.pages.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.ASRVoiceTurn
import me.rerere.rikkahub.R
import me.rerere.rikkahub.service.MessageQueue
import org.junit.Assert.*
import org.junit.Test

class VoiceSessionControllerTest {
    private class FakeAsr : ASRController {
        override val state = MutableStateFlow(ASRState())
        var disposed = false
        var paused = false
        var failOnStart = false
        override fun start(onTranscriptChange: (String) -> Unit) {
            state.value = if (failOnStart) {
                ASRState(status = ASRStatus.Listening, errorMessage = "offline")
            } else {
                ASRState(status = ASRStatus.Listening)
            }
        }
        override fun pauseCapture() { paused = true }
        override fun stop() {}
        override fun dispose() { disposed = true }
        fun begin() {
            state.value = state.value.copy(voiceTurn = ASRVoiceTurn("a"))
        }
        fun end(text: String? = null) {
            state.value = state.value.copy(voiceTurn = ASRVoiceTurn("a", true, text))
        }
    }

    private class Rig {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val queue = MessageQueue()
        val asrs = mutableListOf<FakeAsr>()
        val replies = mutableListOf<CompletableDeferred<String?>>()
        val spoken = mutableListOf<String>()
        val playback = CompletableDeferred<Unit>()
        var stopCount = 0
        var failPlayback = false
        val voice = VoiceSessionController(scope, getString = { it.toString() }) { text ->
            assertTrue(asrs.last().disposed)
            CompletableDeferred<String?>().also {
                replies.add(it)
                queue.enqueue(listOf(UIMessagePart.Text(text)), reply = it)
            }
        }
        var failAllAsr = false
        fun start() = voice.start(
            { FakeAsr().also { it.failOnStart = failAllAsr; asrs.add(it) } },
            {
                assertTrue(asrs.all { asr -> asr.disposed })
                spoken.add(it)
                if (failPlayback) error("playback failed")
                playback.await()
            },
            { stopCount++ },
        )
        suspend fun recorder(after: FakeAsr? = null): FakeAsr {
            awaitCondition {
                asrs.lastOrNull()?.let { it !== after && !it.disposed && it.state.value.status == ASRStatus.Listening } == true
            }
            return asrs.last()
        }
        fun close() { voice.stop(); scope.cancel() }
    }

    @Test fun `without TTS replies do not interrupt listening`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            rig.voice.start(
                createAsr = { FakeAsr().also { rig.asrs.add(it) } },
                speak = null,
                stopSpeaking = {},
            )
            val first = rig.recorder()
            first.end("first")
            val second = rig.recorder(first)
            rig.replies.single().complete("reply")
            awaitCondition { rig.voice.state.value.pendingReplies == 0 }
            assertFalse(second.disposed)
            assertFalse(second.paused)
            assertEquals(VoicePhase.Listening, rig.voice.state.value.phase)
            second.end("second")
            rig.recorder(second)
            assertEquals(2, rig.replies.size)
        } finally { rig.close() }
    }

    @Test fun `new utterances enter queue while earlier reply is still generating`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            rig.start()
            val first = rig.recorder()
            first.end("first")
            val second = rig.recorder(first)
            val generating = rig.queue.takeNext()!!
            assertFalse(generating.reply!!.isCompleted)
            second.end("second")
            val third = rig.recorder(second)
            third.end("third")
            rig.recorder(third)
            assertEquals(listOf("second", "third"), rig.queue.state.value.messages.map {
                (it.parts.single() as UIMessagePart.Text).text
            })
            assertEquals(3, rig.voice.state.value.pendingReplies)
            assertTrue(rig.spoken.isEmpty())
        } finally { rig.close() }
    }

    @Test fun `speech stop waits for final text before enqueueing`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            rig.start()
            val asr = rig.recorder()
            asr.end()
            awaitCondition { rig.voice.state.value.phase == VoicePhase.Transcribing }
            assertTrue(asr.paused)
            assertTrue(rig.replies.isEmpty())
            asr.end("final")
            rig.recorder(asr)
            assertEquals("final", (rig.queue.state.value.messages.single().parts.single() as UIMessagePart.Text).text)
            // Repeated/stale callbacks from a disposed recorder cannot enqueue another message.
            asr.end("duplicate")
            assertEquals(1, rig.replies.size)
        } finally { rig.close() }
    }

    @Test fun `reply during speech waits until current sentence is enqueued`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            rig.start()
            val first = rig.recorder()
            first.end("first")
            val speaking = rig.recorder(first)
            speaking.begin()
            rig.replies.first().complete("reply one")
            awaitCondition { rig.voice.state.value.pendingReplies == 0 }
            assertFalse(speaking.disposed)
            assertTrue(rig.spoken.isEmpty())
            speaking.end()
            awaitCondition { rig.voice.state.value.phase == VoicePhase.Transcribing }
            assertTrue(rig.spoken.isEmpty())
            speaking.end("second")
            awaitCondition { rig.spoken.size == 1 }
            assertEquals(2, rig.replies.size)
            assertTrue(speaking.disposed)
            assertEquals(VoicePhase.Speaking, rig.voice.state.value.phase)
            rig.playback.complete(Unit)
            rig.recorder(speaking)
        } finally { rig.close() }
    }

    @Test fun `replies are spoken in order and capture resumes only after playback`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            rig.start()
            val first = rig.recorder()
            first.end("first")
            val second = rig.recorder(first)
            second.end("second")
            val idle = rig.recorder(second)
            rig.replies[1].complete("reply two")
            assertTrue(rig.spoken.isEmpty())
            rig.replies[0].complete("reply one")
            awaitCondition { rig.spoken.size == 1 }
            assertTrue(idle.disposed)
            assertEquals(listOf("reply one"), rig.spoken)
            assertEquals(VoicePhase.Speaking, rig.voice.state.value.phase)
            rig.playback.complete(Unit)
            awaitCondition { rig.spoken.size == 2 }
            assertEquals(listOf("reply one", "reply two"), rig.spoken)
            rig.recorder(idle)
        } finally { rig.close() }
    }

    @Test fun `withdrawing a queued utterance does not stop voice mode or speak it`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            rig.start()
            val first = rig.recorder()
            first.end("first")
            val second = rig.recorder(first)
            second.end("withdraw")
            rig.recorder(second)
            val removed = rig.queue.state.value.messages.last()
            rig.queue.remove(removed.id)
            assertNull(rig.replies[1].await())
            rig.playback.complete(Unit)
            rig.replies[0].complete("reply one")
            awaitCondition { rig.voice.state.value.pendingReplies == 0 && rig.voice.state.value.phase == VoicePhase.Listening }
            assertEquals(listOf("reply one"), rig.spoken)
            assertTrue(rig.voice.state.value.isActive)
        } finally { rig.close() }
    }

    @Test fun `queue pause resolves its localized message`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            rig.start()
            val first = rig.recorder()
            first.end("hello")
            rig.recorder(first)
            rig.queue.pause()
            awaitCondition { rig.voice.state.value.phase == VoicePhase.Error }
            assertEquals(R.string.chat_page_voice_queue_paused.toString(), rig.voice.state.value.error)
        } finally { rig.close() }
    }

    @Test fun `empty utterance never enters queue`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            rig.start()
            val asr = rig.recorder()
            asr.end("")
            rig.recorder(asr)
            assertTrue(rig.replies.isEmpty())
        } finally { rig.close() }
    }

    @Test fun `ASR and generation errors stop capture and pause voice mode`() = runBlocking<Unit> {
        for (failure in listOf("asr", "generation")) {
            val rig = Rig()
            try {
                rig.start()
                val asr = rig.recorder()
                if (failure == "asr") {
                    // improve-10 M11 - transient ASR failures retry before erroring; make
                    // every retry fail too to reach the terminal Error phase. failAllAsr is
                    // set FIRST: the retry is created synchronously (Unconfined) inside the
                    // error emission below.
                    rig.failAllAsr = true
                    asr.state.value = asr.state.value.copy(errorMessage = "offline")
                } else {
                    asr.end("hello")
                    rig.recorder(asr)
                    rig.replies[0].completeExceptionally(IllegalStateException("failed"))
                }
                awaitCondition { rig.voice.state.value.phase == VoicePhase.Error }
                if (failure == "asr") assertEquals("offline", rig.voice.state.value.error)
                assertTrue(rig.asrs.all { it.disposed })
            } finally { rig.close() }
        }
    }

    @Test fun `a playback failure degrades to a notice instead of ending the session`() = runBlocking<Unit> {
        // improve-10 M11 - TTS failure is per-turn: the reply is already in the chat, the
        // session keeps listening (it reconnects with a fresh recorder).
        val rig = Rig()
        try {
            rig.start()
            val asr = rig.recorder()
            asr.end("hello")
            rig.recorder(asr)
            rig.failPlayback = true
            rig.replies[0].complete("reply")
            awaitCondition { rig.voice.state.value.notice == R.string.chat_page_voice_tts_degraded.toString() }
            assertNotEquals(VoicePhase.Error, rig.voice.state.value.phase)
            // the session reconnects rather than dying
            val next = rig.recorder(asr)
            rig.voice.clearNotice()
            assertNull(rig.voice.state.value.notice)
            next.end("still here")
            awaitCondition { rig.replies.size == 2 }
        } finally { rig.close() }
    }

    @Test fun `a silence timeout keeps the session alive with a nudge`() = runBlocking<Unit> {
        // improve-10 M11 - silence must not consume the failure budget or error the session.
        val rig = Rig()
        try {
            rig.voice.listenSilenceTimeoutMs = 120L
            rig.start()
            val first = rig.recorder()
            awaitCondition { rig.voice.state.value.notice == R.string.chat_page_voice_silence_nudge.toString() }
            assertNotEquals(VoicePhase.Error, rig.voice.state.value.phase)
            assertTrue(first.disposed)
            val second = rig.recorder(first)
            second.end("back")
            awaitCondition { rig.replies.isNotEmpty() }
            assertNotEquals(VoicePhase.Error, rig.voice.state.value.phase)
        } finally { rig.close() }
    }

    @Test fun `silence is not counted while a reply is generating or being spoken`() = runBlocking<Unit> {
        // A long answer used to hit the silence timer mid-speech: the mic reconnected, took
        // the audio focus and froze playback, with a false "still there?" notice.
        val rig = Rig()
        try {
            var speaking = false
            rig.voice.listenSilenceTimeoutMs = 120L
            rig.voice.start(
                createAsr = { FakeAsr().also { rig.asrs.add(it) } },
                speak = null,
                stopSpeaking = {},
                streamTts = StreamingTts(
                    speakSentence = {},
                    isSpeaking = { speaking },
                    stop = { speaking = false },
                ),
                liveReplyText = { null },
            )
            val first = rig.recorder()
            first.end("tell me a long story")
            val second = rig.recorder(first)
            // Generating for several silence windows.
            delay(600)
            assertNull(rig.voice.state.value.notice)
            assertFalse(second.disposed)
            // Generated, and still being spoken for several more windows.
            speaking = true
            rig.replies.single().complete("A long story.")
            awaitCondition { rig.voice.state.value.pendingReplies == 0 }
            delay(600)
            assertNull(rig.voice.state.value.notice)
            assertFalse(second.disposed)
            // Real silence after the answer still nudges.
            speaking = false
            awaitCondition { rig.voice.state.value.notice == R.string.chat_page_voice_silence_nudge.toString() }
        } finally { rig.close() }
    }

    @Test fun `ending voice mode preserves accepted queued messages and detaches late replies`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            rig.start()
            val first = rig.recorder()
            first.end("first")
            val second = rig.recorder(first)
            rig.voice.stop()
            awaitCondition { second.disposed }
            assertFalse(rig.replies.single().isCancelled)
            assertEquals(1, rig.queue.state.value.messages.size)
            rig.replies.single().complete("late reply")
            assertEquals(VoicePhase.Off, rig.voice.state.value.phase)
            assertTrue(rig.spoken.isEmpty())
        } finally { rig.close() }
    }

    @Test fun `ending during playback does not reopen the microphone`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            rig.start()
            val asr = rig.recorder()
            asr.end("hello")
            rig.recorder(asr)
            rig.replies.single().complete("reply")
            awaitCondition { rig.voice.state.value.phase == VoicePhase.Speaking }
            val recorderCount = rig.asrs.size
            rig.voice.stop()
            awaitCondition { rig.stopCount == 2 }
            rig.playback.complete(Unit)
            assertEquals(VoicePhase.Off, rig.voice.state.value.phase)
            assertTrue(rig.asrs.all { it.disposed })
            assertEquals(recorderCount, rig.asrs.size)
        } finally { rig.close() }
    }

    // ---- improve-10 M08/M09 - streaming TTS + barge-in ----

    @Test fun `streaming TTS speaks completed sentences before the reply completes`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val spoken = mutableListOf<String>()
        var live = ""
        var beginCount = 0
        val reply = CompletableDeferred<String?>()
        val voice = VoiceSessionController(scope, getString = { it.toString() }) { reply }
        val asrs = mutableListOf<FakeAsr>()
        try {
            voice.start(
                createAsr = { FakeAsr().also { asrs.add(it) } },
                speak = null,
                stopSpeaking = {},
                streamTts = StreamingTts(
                    beginReply = { beginCount++ },
                    speakSentence = { spoken.add(it) },
                    isSpeaking = { false },
                    stop = {},
                ),
                liveReplyText = { live },
            )
            awaitCondition { asrs.lastOrNull()?.state?.value?.status == ASRStatus.Listening }
            asrs.last().begin()
            asrs.last().end("hi")
            awaitCondition { voice.state.value.pendingReplies == 1 }
            // The reply streams: sentences complete while the deferred is still pending.
            live = "The first sentence already has plenty of words to be spoken aloud. The second sentence keeps going"
            awaitCondition { spoken.isNotEmpty() }
            assertFalse("sentence must be spoken before completion", reply.isCompleted)
            assertEquals(1, beginCount)
            reply.complete("The first sentence already has plenty of words to be spoken aloud. The second sentence keeps going and then ends here.")
            awaitCondition { spoken.size >= 2 }
        } finally {
            voice.stop()
            scope.cancel()
        }
    }

    @Test fun `barge-in stops the streamed playback and the sentence feeder`() = runBlocking<Unit> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val spoken = mutableListOf<String>()
        var live = ""
        var speaking = false
        var stops = 0
        val reply = CompletableDeferred<String?>()
        val voice = VoiceSessionController(scope, getString = { it.toString() }) { reply }
        val asrs = mutableListOf<FakeAsr>()
        try {
            voice.start(
                createAsr = { FakeAsr().also { asrs.add(it) } },
                speak = null,
                stopSpeaking = {},
                streamTts = StreamingTts(
                    speakSentence = { spoken.add(it) },
                    isSpeaking = { speaking },
                    stop = { stops++ },
                ),
                liveReplyText = { live },
            )
            awaitCondition { asrs.lastOrNull()?.state?.value?.status == ASRStatus.Listening }
            asrs.last().begin()
            asrs.last().end("question one")
            awaitCondition { voice.state.value.pendingReplies == 1 }
            // A fresh recorder is up while the reply generates.
            awaitCondition { asrs.size >= 2 && asrs.last().state.value.status == ASRStatus.Listening }
            speaking = true
            live = "A first sentence long enough to be spoken aloud. More text follows after it"
            awaitCondition { spoken.isNotEmpty() }
            // The user talks over the assistant: a new VAD turn starts while speaking.
            asrs.last().begin()
            awaitCondition { stops > 0 }
            val spokenAtBargeIn = spoken.size
            live = live + " and yet more sentences queued after the barge-in happened"
            delay(500)
            assertEquals(
                "the feeder must be cancelled - nothing new is spoken after a barge-in",
                spokenAtBargeIn,
                spoken.size,
            )
        } finally {
            voice.stop()
            scope.cancel()
        }
    }


    @Test fun `a transient ASR failure reconnects without ending the session`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            rig.start()
            val first = rig.recorder()
            first.state.value = first.state.value.copy(errorMessage = "blip")
            // improve-10 M11 - the session retries instead of erroring; a fresh recorder
            // comes up and the conversation continues.
            val second = rig.recorder(first)
            assertTrue(rig.voice.state.value.isActive)
            second.end("still here")
            rig.recorder(second)
            assertEquals(1, rig.replies.size)
        } finally { rig.close() }
    }

    companion object {
        private suspend fun awaitCondition(predicate: () -> Boolean) {
            withTimeout(3000) { while (!predicate()) delay(1) }
        }
    }

    @Test fun `barge-in suppresses the post-completion tail flush`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            var speaking = false
            val streamTts = StreamingTts(
                beginReply = {},
                speakSentence = { sentence -> rig.spoken.add(sentence) },
                isSpeaking = { speaking },
                stop = { speaking = false; rig.stopCount++ },
            )
            var live = ""
            rig.voice.start(
                createAsr = { FakeAsr().also { rig.asrs.add(it) } },
                speak = null,
                stopSpeaking = {},
                streamTts = streamTts,
                liveReplyText = { live },
            )
            val asr = rig.recorder()
            asr.end("tell me a story")
            awaitCondition { rig.replies.isNotEmpty() }
            val reply = rig.replies.last()
            // The session reopens the mic while the reply generates (barge-in design):
            // the OLD recorder is already disposed - talk into the CURRENT capture.
            val mic = rig.recorder(asr)
            // Generation streams the first sentence; playback starts.
            live = "First sentence. Second part still "
            speaking = true
            awaitCondition { rig.spoken.isNotEmpty() }
            // The user talks over the answer (server-VAD turn while it still speaks).
            mic.begin()
            awaitCondition { rig.stopCount > 0 }
            // The reply completes with a tail that must NOT be spoken after the barge-in.
            live = "First sentence. Second part still generating and now finished."
            reply.complete(live)
            awaitCondition { rig.voice.state.value.pendingReplies == 0 }
            delay(400)
            assertTrue("barged-in reply must not resume, spoke: ${rig.spoken}", rig.spoken.size <= 1)
        } finally { rig.close() }
    }

    @Test fun `ui interrupt tears down playback and the tail flush`() = runBlocking<Unit> {
        val rig = Rig()
        try {
            var speaking = false
            val streamTts = StreamingTts(
                beginReply = {},
                speakSentence = { sentence -> rig.spoken.add(sentence) },
                isSpeaking = { speaking },
                stop = { speaking = false; rig.stopCount++ },
            )
            var live = ""
            rig.voice.start(
                createAsr = { FakeAsr().also { rig.asrs.add(it) } },
                speak = null,
                stopSpeaking = {},
                streamTts = streamTts,
                liveReplyText = { live },
            )
            val asr = rig.recorder()
            asr.end("hi")
            awaitCondition { rig.replies.isNotEmpty() }
            live = "A sentence. And more to come. "
            speaking = true
            awaitCondition { rig.spoken.isNotEmpty() }
            rig.voice.interruptSpeaking()
            assertTrue(rig.stopCount > 0)
            val before = rig.spoken.size
            live = "A sentence. And more to come. Plus a tail sentence. "
            rig.replies.last().complete(live)
            awaitCondition { rig.voice.state.value.pendingReplies == 0 }
            delay(300)
            assertEquals(before, rig.spoken.size)
        } finally { rig.close() }
    }
}
