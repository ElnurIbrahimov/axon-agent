package me.rerere.rikkahub.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Audit 2026-10-18 P1.2.6/P1.2.7 - TTS audio focus + lockscreen session arbitration, and the
 * thermal/background policy for local inference. Android media/thermal APIs are device-bound,
 * so the contracts are pinned at the source level.
 */
class TtsAndThermalPolicyTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `tts playback declares speech attributes and requests audio focus`() {
        val player = repoFile("speech/src/main/java/me/rerere/tts/controller/AudioPlayer.kt").readText().replace("\r\n", "\n")
        assertTrue(player.contains("AUDIO_CONTENT_TYPE_SPEECH"))
        assertTrue(player.contains("USAGE_MEDIA"))
        assertTrue("ExoPlayer handles focus (duck/pause on focus loss)", player.contains("handleAudioFocus"))
        assertTrue("the builder is configured before playback starts", player.contains(".setAudioAttributes("))
    }

    @Test
    fun `tts takes over the lockscreen session from music playback`() {
        val session = repoFile(
            "app/src/main/java/me/rerere/rikkahub/service/TtsMediaSession.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("session is active only while speaking", session.contains("s.isActive = speaking"))
        assertTrue("speaking pauses the other player", session.contains("pauseOtherPlayback("))
        assertTrue(session.contains("MediaPlaybackService.ACTION_PAUSE"))
        assertTrue("failure to reach the other service must not crash TTS", session.contains("runCatching {\n            context.startService("))
    }

    @Test
    fun `generation foreground service watches heat and bounds the wake lock`() {
        val service = repoFile(
            "app/src/main/java/me/rerere/rikkahub/service/ChatGenerationForegroundService.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("thermal listener registered while generating", service.contains("registerThermalListener()"))
        // The SEVERE threshold and its hysteresis are behaviour-tested in ThermalStepTest.
        assertTrue("every status goes through the guard", service.contains("ThermalPauseGuard.onThermalStatus(status)"))
        assertTrue("listener is removed with the service", service.contains("unregisterThermalListener()"))
        assertTrue("register guarded by API level", service.contains("Build.VERSION.SDK_INT < Build.VERSION_CODES.Q"))
        assertTrue("wake lock hold is bounded", service.contains("lock.acquire(WAKE_LOCK_TIMEOUT_MS)"))
        assertTrue("timeout constant exists", service.contains("WAKE_LOCK_TIMEOUT_MS = 10L * 60_000L"))
        // A single tool longer than the 10-minute hold (deep_research, a sub-agent, a long ssh)
        // used to lose the lock mid-call: it is renewed every 9 minutes while work runs.
        assertTrue("the hold is renewed before it lapses", service.contains("postDelayed(rearm, WAKE_LOCK_REARM_MS)"))
        assertTrue(service.contains("WAKE_LOCK_REARM_MS = 9L * 60_000L"))
        assertTrue("the renewal re-acquires a held lock", service.contains("acquireWakeLock(force = true)"))
        assertTrue("the renewal stops with the work", service.contains("if (!shouldRun.get()) return"))
        val onDestroy = service.substringAfter("override fun onDestroy()").substringBefore("\n    }\n")
        assertTrue("onDestroy removes the renewal", onDestroy.contains("removeCallbacks(rearm)"))
        val stopBranch = service.substringAfter("if (!shouldRun.get()) {").substringBefore("return START_NOT_STICKY")
        assertTrue("a stop removes the renewal", stopBranch.contains("removeCallbacks(rearm)"))
        // Bounded: the renewals stop after an hour without a fresh start, so a stuck generation
        // still loses the lock as the 10-minute hold used to guarantee.
        assertTrue(service.contains("shouldRenewWakeLock(shouldRun.get(), renewalsSinceStart)"))
        val started = service.substringAfter("override fun onStartCommand(").substringBefore("\n        registerThermalListener()")
        assertTrue("a fresh start resets the count", started.contains("renewalsSinceStart = 0"))
        assertTrue(started.contains("scheduleRearm()"))
        // A start renews a lock already held: without force its old timeout ran on while the
        // renewal was pushed 9 minutes past this start, a gap of up to about 8 minutes.
        assertTrue("a start renews the held lock", started.contains("acquireWakeLock(force = true)"))
        org.junit.Assert.assertFalse(started.contains("acquireWakeLock()\n"))
    }

    @Test
    fun `wake lock renewals stop after six without a fresh start`() {
        assertTrue(shouldRenewWakeLock(workRequested = true, renewalsSinceStart = 0))
        assertTrue(shouldRenewWakeLock(workRequested = true, renewalsSinceStart = 5))
        org.junit.Assert.assertFalse("about an hour is the ceiling", shouldRenewWakeLock(workRequested = true, renewalsSinceStart = 6))
        org.junit.Assert.assertFalse(shouldRenewWakeLock(workRequested = false, renewalsSinceStart = 0))
        org.junit.Assert.assertEquals(6, MAX_WAKE_LOCK_RENEWALS)
    }

    @Test
    fun `the thermal guard stops every active generation and never blocks forever`() {
        val guard = repoFile(
            "app/src/main/java/me/rerere/rikkahub/service/ThermalPauseGuard.kt",
        ).readText().replace("\r\n", "\n")
        assertTrue("active jobs are selected", guard.contains("filterValues { it != null }"))
        assertTrue("every active conversation is stopped", guard.contains("active.forEach { conversationId ->"))
        assertTrue("stop uses the normal generation path", guard.contains("chatService.stopGeneration(conversationId)"))
        assertTrue("job snapshot is time-boxed", guard.contains("withTimeoutOrNull(JOB_SNAPSHOT_TIMEOUT_MS)"))
        assertTrue("no active work is a quiet no-op", guard.contains("no active generation"))
        assertTrue("failures never crash the service", guard.contains("runCatching {"))
        assertTrue("the guard reads the chat's real models", guard.contains("runsOnDeviceIn(chatService.peekConversationState(id), settings)"))
    }

    private val localModel = me.rerere.ai.provider.Model(modelId = "gemma-local", displayName = "Gemma")
    private val cloudModel = me.rerere.ai.provider.Model(modelId = "deepseek-chat", displayName = "DeepSeek")
    private val localAssistant = me.rerere.rikkahub.data.model.Assistant(name = "Pocket", chatModelId = localModel.id)
    private val cloudAssistant = me.rerere.rikkahub.data.model.Assistant(name = "Axon")
    private val thermalSettings = me.rerere.rikkahub.data.datastore.Settings.dummy().copy(
        assistants = listOf(localAssistant, cloudAssistant),
        providers = listOf(
            me.rerere.ai.provider.ProviderSetting.OpenAI(models = listOf(cloudModel)),
            me.rerere.ai.provider.ProviderSetting.LlamaCppLocal(models = listOf(localModel)),
        ),
        chatModelId = cloudModel.id,
    )

    @Test
    fun `the thermal guard sees a model the assistant pins`() {
        // The guard read conversation.chatModelId ?: the app default, so a chat on an assistant
        // pinned to an on-device model was not stopped at SEVERE.
        val chat = me.rerere.rikkahub.data.model.Conversation.ofId(kotlin.uuid.Uuid.random(), assistantId = localAssistant.id)
        org.junit.Assert.assertEquals(listOf(localModel.id), thermalModelIds(chat, thermalSettings))
        assertTrue(runsOnDeviceIn(chat, thermalSettings))
        org.junit.Assert.assertFalse(
            "the chat's own model still wins over the assistant's",
            runsOnDeviceIn(chat.copy(chatModelId = cloudModel.id), thermalSettings),
        )
        org.junit.Assert.assertEquals(listOf(cloudModel.id), thermalModelIds(null, thermalSettings))
    }

    @Test
    fun `the thermal guard sees a room member on an on-device model`() {
        val room = me.rerere.rikkahub.data.model.Conversation(
            assistantId = cloudAssistant.id,
            messageNodes = emptyList(),
            participants = listOf(localAssistant.id),
            roomHostId = cloudAssistant.id,
            roomMode = me.rerere.rikkahub.room.RoomMode.MENTION,
        )
        org.junit.Assert.assertEquals(listOf(cloudModel.id, localModel.id), thermalModelIds(room, thermalSettings))
        assertTrue("one member on the phone is enough", runsOnDeviceIn(room, thermalSettings))
        org.junit.Assert.assertFalse(runsOnDeviceIn(room.copy(participants = emptyList()), thermalSettings))
    }

    @Test
    fun `a one-member room resolves its model like a one-to-one chat, as the engine does`() {
        // The engine treats a room of one as a plain chat (the chat's own pick, else the
        // assistant's); the guard read the room's per-member model instead.
        val alone = me.rerere.rikkahub.data.model.Conversation(
            assistantId = cloudAssistant.id,
            messageNodes = emptyList(),
            participants = emptyList(),
            roomHostId = cloudAssistant.id,
            roomMode = me.rerere.rikkahub.room.RoomMode.MENTION,
            chatModelId = localModel.id,
        )
        org.junit.Assert.assertEquals(listOf(localModel.id), thermalModelIds(alone, thermalSettings))
        assertTrue(runsOnDeviceIn(alone, thermalSettings))
    }
}
