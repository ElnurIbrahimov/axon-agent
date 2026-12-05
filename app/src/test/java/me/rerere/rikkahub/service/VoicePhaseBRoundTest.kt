package me.rerere.rikkahub.service

import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 Phase B remainder - M10 voice FGS, M12 voice approvals, M13 TTS session, M16 audio. */
class VoicePhaseBRoundTest {

    @Test
    fun `M10 voice foreground service replaces keepScreenOn`() {
        val svc = SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/VoiceSessionForegroundService.kt")
        assertTrue(svc.contains("FOREGROUND_SERVICE_TYPE_MICROPHONE"))
        assertTrue(svc.contains("startForegroundService"))

        val mode = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/VoiceMode.kt")
        assertTrue(mode.contains("VoiceSessionForegroundService.start(fgsContext)"))
        assertTrue(mode.contains("VoiceSessionForegroundService.stop(fgsContext)"))
        assertFalse("keepScreenOn must be dropped", mode.contains("keepScreenOn"))
        // deep-20 C04 - no lifecycle-stop observer may kill the session: the FGS exists
        // precisely for screen-off / app-switch survival.
        assertFalse("no stop-on-lifecycle observer", mode.contains("ON_STOP"))
        assertFalse(mode.contains("LifecycleEventObserver"))

        val manifest = SourcePin.text("app/src/main/AndroidManifest.xml")
        assertTrue(manifest.contains("VoiceSessionForegroundService"))
        assertTrue(manifest.contains("FOREGROUND_SERVICE_MICROPHONE"))
        assertTrue(manifest.contains("android:foregroundServiceType=\"microphone\""))
    }

    @Test
    fun `M12 voice approvals intercept decisions`() {
        val controller = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/VoiceSessionController.kt")
        assertTrue(controller.contains("utteranceInterceptor"))
        assertTrue(controller.contains("utteranceInterceptor?.invoke(event.text)"))

        val mode = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/VoiceMode.kt")
        // The decision itself is behaviour-tested in VoiceDecisionTest.
        assertTrue(mode.contains("parseVoiceDecision("))
        assertTrue(mode.contains("handleToolApproval("))
        assertTrue(mode.contains("chat_page_voice_approval_ask"))

        val strings = SourcePin.text("app/src/main/res/values/strings.xml")
        assertTrue(strings.contains("chat_page_voice_approval_ask"))
    }

    @Test
    fun `M13 TTS rides a MediaSession`() {
        val session = SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/TtsMediaSession.kt")
        assertTrue(session.contains("MediaSessionCompat"))
        assertTrue(session.contains("onPlay() = ttsController.resume()"))
        assertTrue(session.contains("onSkipToNext() = ttsController.skipNext()"))
        assertTrue(session.contains("STATE_PLAYING"))
        // The field must not be named `controller`: inside apply{} MediaSessionCompat's own
        // synthetic `controller` property shadows it (compile-time trap, fixed once).
        assertFalse(session.contains("= controller.resume()"))

        val app = SourcePin.text("app/src/main/java/me/rerere/rikkahub/AxonApp.kt")
        assertTrue(app.contains("TtsMediaSession.attach(this)"))
    }

    @Test
    fun `M16 inline audio player plus picker for every provider`() {
        val player = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/components/message/InlineAudioPlayer.kt")
        assertTrue(player.contains("MediaPlayer"))
        assertTrue(player.contains("prepareAsync"))

        val message = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessage.kt")
        assertTrue(message.contains("InlineAudioPlayer(url = part.url)"))

        val picker = SourcePin.text("app/src/main/java/me/rerere/rikkahub/ui/components/ai/FilesPicker.kt")
        assertTrue(picker.contains("AudioPickButton(onClick = onPickAudio"))
        // The small-print note under the tiles was dropped with the "+" sheet tidy-up.
    }
}
