package me.rerere.rikkahub.di

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SOTA round C - streaming voice: the TTS controller must be a Koin singleton so the UI
 * TTS state and any service-side sentence streaming share ONE playback queue; and the UI
 * state must inject it instead of constructing a per-composition instance.
 */
class TtsControllerBindingTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found from ${System.getProperty("user.dir")}")
    }

    @Test
    fun `controller is registered as a singleton and injected by the UI state`() {
        val appModule = repoFile("app/src/main/java/me/rerere/rikkahub/di/AppModule.kt").readText().replace("\r\n", "\n")
        assertTrue(
            "AppModule must register TtsController as a single",
            appModule.contains("me.rerere.tts.controller.TtsController(get(), get())"),
        )
        val tts = repoFile("app/src/main/java/me/rerere/rikkahub/ui/hooks/TTS.kt").readText().replace("\r\n", "\n")
        assertFalse(
            "the UI state must not construct its own TtsController",
            tts.contains("TtsController(context, ttsManager)"),
        )
        assertTrue(
            "the UI state must inject the shared controller",
            tts.contains("private val controller: TtsController by inject()"),
        )
        assertFalse(
            "the shared controller must never be disposed by a UI teardown",
            tts.contains("controller.dispose()"),
        )
    }
}
