package me.rerere.rikkahub.service

import android.app.Application
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Ten-lens 09-P2 - a background FGS-start block surfaces ONE actionable notification
 * instead of a log-only no-op; everything else keeps the plain log path.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TelegramBotReviveTest {

    @Test
    fun `the system's background-start refusal is classified as blocked, wrapped or not`() {
        // F.2: the classifier had no positive case, so a rename on Android's side went unseen.
        val refusal = android.app.ForegroundServiceStartNotAllowedException("not allowed")
        assertTrue(isFgsStartBlocked(refusal))
        assertTrue(isFgsStartBlocked(IllegalStateException("start failed", refusal)))
    }

    @Test
    fun `only the fgs-blocked class of failure is classified as blocked`() {
        assertFalse(isFgsStartBlocked(RuntimeException("boom")))
        assertFalse(isFgsStartBlocked(IllegalStateException("wrapped", RuntimeException("cause"))))
    }

    @Test
    fun `the worker routes the block to the revive notification`() {
        val src = File("src/main/java/me/rerere/rikkahub/service/TelegramBotHealthWorker.kt").readText().replace("\r\n", "\n")
        assertTrue(src.contains("if (!isFgsStartBlocked(error))"))
        assertTrue(src.contains("notifyReviveBlocked()"))
        assertTrue(src.contains("ForegroundServiceStartNotAllowedException"))
        assertTrue("one fixed notification id, no stacking", src.contains("REVIVE_NOTIF_ID"))
    }

    @Test
    fun `a flapping poll loop restarts and tells him once, and never stops the bot`() {
        // A stall escalation used to stopSelf() and wait for an hourly worker that Android
        // usually refuses from the background, so the bot stayed dead after the network healed.
        val src = File("src/main/java/me/rerere/rikkahub/service/TelegramBotService.kt").readText().replace("\r\n", "\n")
        val start = src.indexOf("private fun escalatePollStall()")
        assertTrue("the escalation hook exists", start >= 0)
        val body = src.substring(start, src.indexOf("\n    private fun ", start + 1))
        assertFalse("the escalation never stops the service", body.contains("stopSelf"))
        assertTrue(body.contains("restartPollLoop()"))
        assertTrue(body.contains("postUnreachableNotice()"))
        assertTrue(src.contains("onRecovered = ::onPollRecovered"))
    }

    @Test
    fun `the unreachable notice never outlives the service or a fresh checker`() {
        // It was cancelled only when a poll answered; a stop, a kill or a restart left it up
        // with no checker left to take it down.
        val src = File("src/main/java/me/rerere/rikkahub/service/TelegramBotService.kt").readText().replace("\r\n", "\n")
        val onDestroy = src.substringAfter("override fun onDestroy()").substringBefore("\n    }\n")
        assertTrue("onDestroy takes it down", onDestroy.contains("clearUnreachableNotice()"))
        val checkerStart = src.substringAfter("if (pollStallCheckerJob?.isActive != true) {").substringBefore("pollStallCheckerJob = scope.launch")
        assertTrue("a fresh checker starts without it", checkerStart.contains("clearUnreachableNotice()"))
        val clear = src.substringAfter("private fun clearUnreachableNotice()").substringBefore("\n    }\n")
        assertTrue(clear.contains("cancelNotification(UNREACHABLE_NOTICE_ID)"))
        assertTrue(clear.contains("unreachableNoticeUp.set(false)"))
    }
}
