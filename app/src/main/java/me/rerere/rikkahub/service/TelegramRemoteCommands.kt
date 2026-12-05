package me.rerere.rikkahub.service

import android.util.Log
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.AgentPause
import me.rerere.rikkahub.data.ai.tools.local.captureWithRateLimitRetry
import me.rerere.rikkahub.utils.sendNotification
import me.rerere.rikkahub.workflow.record.ScreenRecorder
import me.rerere.rikkahub.workflow.execution.WorkflowEngine

/**
 * P9d - the phone from Telegram: see its screen, see what runs, pause and resume the agent, and
 * get back the approvals still waiting. Built-in commands: no model call, no tokens.
 */
private const val TAG = "TelegramRemote"

/** /pause and /resume: the same gate as the pill's Pause. */
internal suspend fun TelegramBotService.handlePauseCommand(chatId: Long, pause: Boolean) {
    val text = if (pause) {
        AgentPause.pause(AgentPause.OWNER_BUTTON)
        "⏸ Paused. The agent waits before its next screen action. /resume to go on, /stop to stop."
    } else {
        val was = AgentPause.isPaused
        AgentPause.resume()
        if (was) "▶️ Going on." else "▶️ Nothing was paused."
    }
    runCatching { client.sendMessage(chatId, text) }.onFailure { Log.w(TAG, "pause reply failed", it) }
}

/** /runs: what is running now (chats generating, workflows), and whether the agent is paused. */
internal suspend fun TelegramBotService.handleRunsCommand(chatId: Long) {
    val workflows = runCatching { org.koin.java.KoinJavaComponent.getKoin().get<WorkflowEngine>().activeRuns.value }
        .onFailure { Log.w(TAG, "workflow runs unreadable", it) }
        .getOrDefault(emptyMap())
    val chats = runCatching { chatService.generatingConversationIds() }
        .onFailure { Log.w(TAG, "running chats unreadable", it) }
        .getOrDefault(emptyList())
    val text = runsSummary(
        chats.size,
        workflows.values.map { run -> "${run.name} (step ${run.currentIndex + 1} of ${run.total})" },
        AgentPause.isPaused,
    )
    runCatching { client.sendMessage(chatId, text) }.onFailure { Log.w(TAG, "runs reply failed", it) }
}

/** The /runs reply: plain lines a phone shows at a glance. */
internal fun runsSummary(generatingChats: Int, workflowRuns: List<String>, paused: Boolean): String = buildString {
    if (generatingChats == 0 && workflowRuns.isEmpty()) {
        append("Nothing is running.")
    } else {
        if (generatingChats > 0) appendLine("💬 $generatingChats chat${if (generatingChats == 1) "" else "s"} working")
        workflowRuns.take(MAX_RUN_LINES).forEach { appendLine("⚙️ $it") }
        if (workflowRuns.size > MAX_RUN_LINES) appendLine("… and ${workflowRuns.size - MAX_RUN_LINES} more")
    }
    if (paused) append("\n⏸ The agent is paused: /resume to go on.")
}.trim()

private const val MAX_RUN_LINES = 8

/** /screen: a screenshot of what the phone shows now, sent here. */
internal suspend fun TelegramBotService.handleScreenCommand(chatId: Long) {
    val svc = RikkaAccessibilityService.instance
    if (svc == null) {
        runCatching { client.sendMessage(chatId, "📵 Screen access is off: turn on Axon's accessibility service on the phone.") }
            .onFailure { Log.w(TAG, "screen reply failed", it) }
        return
    }
    screenRefusalNow(svc)?.let { refusal ->
        runCatching { client.sendMessage(chatId, refusal) }.onFailure { Log.w(TAG, "screen reply failed", it) }
        return
    }
    FingerRing.hideAll(svc)
    val (shot, lateRefusal) = captureScreenRechecked({ svc.captureScreenshot(0) }, { screenRefusalNow(svc) })
    if (shot == null) {
        runCatching { client.sendMessage(chatId, lateRefusal ?: "📵 Could not take a screenshot.") }
            .onFailure { Log.w(TAG, "screen reply failed", it) }
        return
    }
    when (shot) {
        is RikkaAccessibilityService.ScreenshotOutcome.Success -> {
            val file = java.io.File(cacheDir, "telegram-screen-${System.currentTimeMillis()}.jpg")
            try {
                file.outputStream().use { shot.bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, SCREEN_JPEG_QUALITY, it) }
                shot.bitmap.recycle()
                runCatching { client.sendPhoto(chatId, file, caption = "📱 The screen now") }
                    .onSuccess { postScreenSentNotice() }
                    .onFailure { Log.w(TAG, "screen photo failed", it) }
            } finally {
                file.delete()
            }
        }
        is RikkaAccessibilityService.ScreenshotOutcome.Failure ->
            runCatching { client.sendMessage(chatId, "📵 Could not take a screenshot: ${shot.reason}") }
                .onFailure { Log.w(TAG, "screen reply failed", it) }
    }
}

private const val SCREEN_JPEG_QUALITY = 80

/**
 * The /screen capture through [captureWithRateLimitRetry]. The retry comes 1.1 s after the first
 * try, when the phone may have locked or opened a password app, so [refusal] is asked again before
 * it. Returns the shot, or the refusal that stopped the retry.
 */
internal suspend fun captureScreenRechecked(
    capture: suspend () -> RikkaAccessibilityService.ScreenshotOutcome,
    refusal: suspend () -> String?,
    wait: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
): Pair<RikkaAccessibilityService.ScreenshotOutcome?, String?> {
    var late: String? = null
    var captures = 0
    val shot = captureWithRateLimitRetry(
        capture = {
            if (captures++ > 0) late = refusal()
            if (late == null) capture() else RikkaAccessibilityService.ScreenshotOutcome.Failure("refused")
        },
        wait = wait,
    )
    return late?.let { null to it } ?: (shot to null)
}

/** Why /screen must not send what the phone shows right now ([screenCommandRefusal]). */
private fun TelegramBotService.screenRefusalNow(svc: RikkaAccessibilityService): String? {
    val km = getSystemService(android.app.KeyguardManager::class.java)
    val locked = km == null || km.isKeyguardLocked || km.isDeviceLocked
    val pkg = runCatching { svc.rootInActiveWindow?.packageName?.toString() }
        .onFailure { Log.w(TAG, "foreground app unreadable", it) }
        .getOrNull()
    return screenCommandRefusal(locked, pkg)
}

/**
 * Why /screen must not send the screen now, or null when it may: a locked phone (its lock screen
 * shows notifications), the notification shade (it can show codes), an app that cannot be named,
 * or a password or authenticator app.
 */
internal fun screenCommandRefusal(locked: Boolean, pkg: String?): String? = when {
    locked -> "🔒 The phone is locked: unlock it to use /screen."
    pkg == null -> "📵 Can't tell which app is on screen, so no screenshot."
    pkg == "com.android.systemui" -> "📵 The notification shade is open (it can show codes), so no screenshot."
    ScreenRecorder.SENSITIVE_PACKAGES.any { pkg.startsWith(it) } -> "📵 A password or code app is on screen, so no screenshot."
    else -> null
}

/** The phone's own note that /screen sent what it showed, so a screenshot never leaves unseen. */
private fun TelegramBotService.postScreenSentNotice() {
    val posted = sendNotification(channelId = TelegramBotService.CHANNEL_ID, notificationId = SCREEN_SENT_NOTICE_ID) {
        title = getString(R.string.telegram_screen_sent_notice)
        autoCancel = true
    }
    if (!posted) Log.w(TAG, "screen-sent notice not posted")
}

private const val SCREEN_SENT_NOTICE_ID = 0x5C2EE1

/** /pending: the approvals still waiting, each as a fresh card with its buttons. */
internal suspend fun TelegramBotService.handlePendingCommand(chatId: Long) {
    val count = runCatching { resendPendingApprovals(chatId) }
        .onFailure { Log.w(TAG, "pending approvals unreadable", it) }
        .getOrDefault(-1)
    val text = when {
        count < 0 -> "Could not read the waiting approvals."
        count == 0 -> "✅ Nothing waits for your OK."
        else -> "☝️ $count waiting for your OK (cards above)."
    }
    runCatching { client.sendMessage(chatId, text) }.onFailure { Log.w(TAG, "pending reply failed", it) }
}
