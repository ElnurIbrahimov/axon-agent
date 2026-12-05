package me.rerere.rikkahub.data.ai.tools.local

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import me.rerere.rikkahub.service.RecordingForegroundService
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.toolEnvelopeMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** W4: record_audio records for up to 30 minutes (was 5), and the turn clock doesn't cut it off. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MicRecorderToolTest {

    @Test
    fun recordCapRaised() {
        assertEquals(30 * 60_000, RECORD_MAX_MS)
        assertEquals(RECORD_MAX_MS, recordDurationMs(45 * 60_000))
        assertEquals(20 * 60_000, recordDurationMs(20 * 60_000))
        assertEquals(10_000, recordDurationMs(null))
        assertEquals(1_000, recordDurationMs(10))
        // A turn with a minute left still gives the recording its full length.
        assertTrue(toolEnvelopeMs("record_audio", remainingMs = 60_000) > RECORD_MAX_MS)
        val schema = micRecorderTool(ApplicationProvider.getApplicationContext()).parameters() as InputSchema.Obj
        val description = schema.properties["duration_ms"]!!.jsonObject["description"]!!.jsonPrimitive.content
        assertTrue(description, description.contains("max 1800000"))
    }

    /** "Record the meeting, then summarise it" stays one turn: the recording's own time is given back to the turn. */
    @Test
    fun aRecordingDoesNotSpendTheTurn() {
        val deadline = 600_000L
        assertEquals(deadline + 25 * 60_000L, me.rerere.rikkahub.data.ai.deadlineAfterTool(deadline, "record_audio", 25 * 60_000L, 0L))
        assertEquals(deadline, me.rerere.rikkahub.data.ai.deadlineAfterTool(deadline, "web_fetch", 5_000L, 0L))
        assertEquals(deadline, me.rerere.rikkahub.data.ai.deadlineAfterTool(deadline, "record_audio", -1L, 0L))
        // Fix round 1, I1: at most RECORD_MAX_MS a turn in all.
        assertEquals(deadline + 5 * 60_000L, me.rerere.rikkahub.data.ai.deadlineAfterTool(deadline, "record_audio", 25 * 60_000L, 25 * 60_000L))
        assertEquals(deadline, me.rerere.rikkahub.data.ai.deadlineAfterTool(deadline, "record_audio", 25 * 60_000L, RECORD_MAX_MS.toLong()))
    }

    /** What the phone answers, faked: whether Axon has a visible screen and whether the mic service started. */
    private class FakeMicHost(
        private val visible: Boolean,
        private val serviceStarts: Boolean = true,
        private val recorderThrows: Boolean = false,
        private val voiceSession: Boolean = false,
    ) : MicHost {
        override fun voiceSessionHoldsMic() = voiceSession
        var started = 0
        var stopped = 0
        override fun appVisible() = visible
        override suspend fun startMicService(): Boolean {
            started++
            return serviceStarts
        }
        override fun stopMicService() {
            stopped++
        }
        override fun newRecorder(): MediaRecorder =
            if (recorderThrows) throw IllegalStateException("no audio stack") else MediaRecorder(ApplicationProvider.getApplicationContext<Application>())
    }

    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    private fun record(host: MicHost, durationMs: Int = 1_000): JsonObject = runBlocking {
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val out = micRecorderTool(app, host).execute(Json.parseToJsonElement("""{"duration_ms":$durationMs}"""))
        Json.parseToJsonElement((out.single() as UIMessagePart.Text).text).jsonObject
    }

    /** Fix round 1, I2: Android gives a background app a silent mic, so a start from the background is refused up front. */
    @Test
    fun aBackgroundStartIsRefused() {
        val background = FakeMicHost(visible = false)
        val out = record(background)
        assertEquals("mic_needs_app_open", out["error"]!!.jsonPrimitive.content)
        assertTrue(out.toString(), out["detail"]!!.jsonPrimitive.content.contains("Open Axon and ask again"))
        assertEquals("no service, no recording", 0, background.started)

        // Wave 2 (W fix 2): a visible app whose microphone service did not come up in time is not
        // "in the background": it says the service didn't start, and to try again.
        val refused = FakeMicHost(visible = true, serviceStarts = false)
        val notStarted = record(refused)
        assertEquals("mic_service_not_started", notStarted["error"]!!.jsonPrimitive.content)
        assertTrue(notStarted.toString(), notStarted["detail"]!!.jsonPrimitive.content.contains("Try again"))
        // Wave 2: a start was attempted, so the finally stops it (a stop before promotion is safe).
        assertEquals(1, refused.stopped)
    }

    /**
     * Wave 2: a turn cancelled while record_audio waits up to 3 s for the service to reach the
     * foreground used to leave RecordingForegroundService and "Axon is recording" up: the service
     * was marked up only after startMicService returned.
     */
    @Test
    fun aCancelDuringTheReadinessWaitStopsTheService() = runBlocking {
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val entered = CompletableDeferred<Unit>()
        var started = 0
        var stopped = 0
        val waitsForever = object : MicHost {
            override fun appVisible() = true
            override suspend fun startMicService(): Boolean {
                started++
                entered.complete(Unit)
                awaitCancellation()
            }
            override fun stopMicService() {
                stopped++
            }
            override fun newRecorder(): MediaRecorder = error("never reached")
        }
        val call = launch { micRecorderTool(app, waitsForever).execute(Json.parseToJsonElement("""{"duration_ms":1000}""")) }
        entered.await()
        call.cancelAndJoin()
        assertEquals(1, started)
        assertEquals("the service started for it is stopped", 1, stopped)
    }

    /**
     * Wave 2 (W fix 1): voice mode with the screen locked holds the mic in its own service, so
     * record_audio records under it instead of refusing with "Axon is in the background".
     */
    @Test
    fun aLockedVoiceSessionStillRecords() {
        val locked = FakeMicHost(visible = false, voiceSession = true)
        val out = record(locked)
        assertFalse(out.toString(), out.containsKey("error"))
        assertTrue(out.toString(), out.containsKey("path"))
        assertEquals("no second microphone service from the background", 0, locked.started)
        assertEquals(0, locked.stopped)
        // No voice session and no screen: refused as before.
        assertEquals("mic_needs_app_open", record(FakeMicHost(visible = false))["error"]!!.jsonPrimitive.content)
    }

    /** Wave 2 (W fix 1 test gap): the real host reads the process lifecycle and the voice service. */
    @Test
    fun theRealHostReadsVisibilityAndTheVoiceSession() {
        val host = AndroidMicHost(app)
        val registry = androidx.lifecycle.ProcessLifecycleOwner.get().lifecycle as androidx.lifecycle.LifecycleRegistry
        val before = registry.currentState
        try {
            registry.currentState = androidx.lifecycle.Lifecycle.State.STARTED
            assertTrue("a started screen is visible", host.appVisible())
            registry.currentState = androidx.lifecycle.Lifecycle.State.CREATED
            assertFalse("only created (screen off, app in the background) is not", host.appVisible())
        } finally {
            if (before != androidx.lifecycle.Lifecycle.State.INITIALIZED) registry.currentState = before
        }

        assertFalse(host.voiceSessionHoldsMic())
        val voice = Robolectric.buildService(me.rerere.rikkahub.service.VoiceSessionForegroundService::class.java).create().startCommand(0, 1)
        assertTrue("voice mode's service holds the mic", host.voiceSessionHoldsMic())
        voice.destroy()
        assertFalse(host.voiceSessionHoldsMic())
    }

    /** Fix round 1, I2: the recording runs under a microphone foreground service, stopped when it ends. */
    @Test
    fun aRecordingRunsUnderTheMicrophoneService() {
        val host = FakeMicHost(visible = true)
        record(host)
        assertEquals(1, host.started)
        assertEquals(1, host.stopped)

        val service = Robolectric.buildService(me.rerere.rikkahub.service.RecordingForegroundService::class.java)
            .create().startCommand(0, 1).get()
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, service.foregroundServiceType)
    }

    /** Fix round 1, I2: a recording that heard nothing at all says so instead of passing for a capture. */
    @Test
    fun anAllZeroLevelIsSilent() = runBlocking {
        assertFalse(listenFor(1_000, pollMs = 100) { 0 })
        var reads = 0
        assertTrue(listenFor(1_000, pollMs = 100) { if (++reads == 3) 1_200 else 0 })

        // Robolectric's recorder hears nothing: the result is marked silent, with why.
        val out = record(FakeMicHost(visible = true))
        assertEquals(true, out["silent"]?.jsonPrimitive?.booleanOrNull)
        assertTrue(out.toString(), out["note"]!!.jsonPrimitive.content.contains("silent"))
    }

    /** Wave 2 (W fix 1): two chats recording at once share the service; the last to finish stops it. */
    @Test
    fun twoRecordingsShareTheServiceUntilTheLastStops() = runBlocking {
        var stops = 0
        val counting = object : ContextWrapper(app) {
            override fun stopService(name: Intent?): Boolean {
                stops++
                return super.stopService(name)
            }
        }
        assertTrue(RecordingForegroundService.start(counting))
        assertTrue("the second recording joins it", RecordingForegroundService.start(counting))
        Robolectric.buildService(RecordingForegroundService::class.java).create().startCommand(0, 1)
        assertTrue(RecordingForegroundService.awaitForeground(1_000))

        RecordingForegroundService.stop(counting)
        assertEquals("the first to finish leaves it to the other", 0, stops)
        assertTrue("still in the foreground for the second", RecordingForegroundService.awaitForeground(50))

        RecordingForegroundService.stop(counting)
        assertEquals("the last stop takes it down", 1, stops)
        RecordingForegroundService.stop(counting)
        assertEquals("a stop with nothing held does nothing", 1, stops)
    }

    /**
     * Wave 4 (ref-count race): the last stop and a new start no longer interleave. A recording that
     * starts while the previous one's stopService is still running used to start first and then be
     * stopped by it; now its start waits for the stop to finish.
     */
    @Test
    fun aStartDuringTheLastStopWaitsForIt() {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val stopEntered = java.util.concurrent.CountDownLatch(1)
        val releaseStop = java.util.concurrent.CountDownLatch(1)
        val stopping = object : ContextWrapper(app) {
            override fun stopService(name: Intent?): Boolean {
                events += "stop-begin"
                stopEntered.countDown()
                releaseStop.await(5, java.util.concurrent.TimeUnit.SECONDS)
                events += "stop-end"
                return super.stopService(name)
            }
        }
        val starting = object : ContextWrapper(app) {
            override fun startService(service: Intent?): ComponentName? {
                events += "start"
                return super.startService(service)
            }
        }
        assertTrue(RecordingForegroundService.start(app))
        val first = Thread { RecordingForegroundService.stop(stopping) }.apply { start() }
        assertTrue(stopEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val second = Thread { RecordingForegroundService.start(starting) }.apply { start() }
        Thread.sleep(200)
        releaseStop.countDown()
        first.join(5_000)
        second.join(5_000)
        assertEquals(listOf("stop-begin", "stop-end", "start"), events.toList())
        RecordingForegroundService.stop(app)
    }

    /** Wave 2 (W fix 1): a file that heard nothing proves no capture: DISPATCHED, never VERIFIED. */
    @Test
    fun aSilentRecordingIsNotVerified() {
        assertFalse(recordingProvesCapture(bytes = 48_000, heard = false))
        assertFalse(recordingProvesCapture(bytes = 0, heard = true))
        assertTrue(recordingProvesCapture(bytes = 48_000, heard = true))
    }

    /** Fix round 2: a recorder that can't even be made still takes the service and its notification down. */
    @Test
    fun aThrowingRecorderLeavesNoService() {
        val host = FakeMicHost(visible = true, recorderThrows = true)
        val out = record(host)
        assertTrue(out.toString(), out["error"]!!.jsonPrimitive.content.startsWith("recorder failed"))
        assertEquals(1, host.started)
        assertEquals("the service started for it is stopped", 1, host.stopped)
    }

    /**
     * Fix round 2: the service is started plainly (startService), so it owes Android no
     * startForeground: a stop that comes first, or a refused startForeground and its stopSelf,
     * can't crash the app. Robolectric can't show the crash itself; it shows the start kind, that a
     * refused promotion stops the service and reports it, and that a promoted one reports ready.
     */
    @Test
    fun theServiceStartsPlainSoAnEarlyStopCannotCrash() = runBlocking {
        var plain = 0
        var foreground = 0
        val counting = object : ContextWrapper(app) {
            override fun startService(service: Intent?): ComponentName? {
                plain++
                return super.startService(service)
            }
            override fun startForegroundService(service: Intent?): ComponentName? {
                foreground++
                return super.startForegroundService(service)
            }
        }
        assertTrue(RecordingForegroundService.start(counting))
        assertEquals(1, plain)
        assertEquals("never startForegroundService", 0, foreground)
        // A stop before the service reached the foreground: nothing waits for it, nothing is ready.
        RecordingForegroundService.stop(counting)
        assertFalse(RecordingForegroundService.awaitForeground(50))

        // Android refuses the promotion (Axon went to the background): the service stops itself, and says so.
        assertTrue(RecordingForegroundService.start(app))
        val refused = Robolectric.buildService(RecordingForegroundService::class.java).create()
        Shadows.shadowOf(refused.get()).setThrowInStartForeground(SecurityException("background"))
        refused.startCommand(0, 1)
        assertTrue(Shadows.shadowOf(refused.get()).isStoppedBySelf)
        assertFalse(RecordingForegroundService.awaitForeground(50))
        // record_audio stops after every start it attempted, a refused one included.
        RecordingForegroundService.stop(app)

        // A promotion that goes through: ready, so the recording may begin.
        assertTrue(RecordingForegroundService.start(app))
        Robolectric.buildService(RecordingForegroundService::class.java).create().startCommand(0, 1)
        assertTrue(RecordingForegroundService.awaitForeground(1_000))
        RecordingForegroundService.stop(app)
    }
}
