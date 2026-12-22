package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-20 C27 (L15) pins: FGS phase updates reuse the full builder (contentIntent), the
 * UI interrupt routes through the session, and the ASR error toast is nonce-keyed (that every
 * speech engine's error raises the nonce and releases capture + socket: AsrErrorContractTest).
 */
class VoiceC27WiringTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun src(relative: String) = repoFile(relative).readText().replace("\r\n", "\n")

    @Test
    fun `fgs update reuses the full builder`() {
        val fgs = src("app/src/main/java/me/rerere/rikkahub/service/VoiceSessionForegroundService.kt")
        assertTrue(fgs.contains("buildVoiceNotification(app, text)"))
        assertTrue(fgs.contains("internal fun buildVoiceNotification(context: Context, text: String)"))
        assertTrue(fgs.contains("setContentIntent("))
    }

    @Test
    fun `interrupt routes through the session and the error toast is nonce-keyed`() {
        val chatPage = src("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt")
        assertTrue(chatPage.contains("onInterruptVoiceMode = vm.voiceSession::interruptSpeaking"))
        val controller = src("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/VoiceSessionController.kt")
        assertTrue(controller.contains("fun interruptSpeaking()"))
        assertTrue("barge-in suppresses the tail flush", controller.contains("val suppressed = bargedIn.getAndSet(false)") && controller.contains("if (!suppressed && authoritative.isNotBlank())"))
        val input = src("app/src/main/java/me/rerere/rikkahub/ui/components/ai/ChatInput.kt")
        assertTrue(input.contains("LaunchedEffect(asrState.errorNonce)"))
        assertTrue(input.contains("onInterruptVoiceMode ?: { voiceTtsState.stop() }"))
    }

    @Test
    fun `tts providers gate request logs`() {
        val dir = "speech/src/main/java/me/rerere/tts/provider/providers/"
        for (name in listOf(
            "ElevenLabsTTSProvider.kt",
            "FishAudioTTSProvider.kt",
            "GeminiTTSProvider.kt",
            "GroqTTSProvider.kt",
            "MiniMaxTTSProvider.kt",
            "OpenAITTSProvider.kt",
            "QwenTTSProvider.kt",
            "StepTTSProvider.kt",
        )) {
            val text = src(dir + name)
            assertTrue(name, text.contains("import me.rerere.common.android.Logging"))
            assertTrue(name, text.contains("if (Logging.isDebugLoggingEnabled()) {"))
        }
    }
}
