package me.rerere.rikkahub.service

import android.graphics.Bitmap
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.tools.local.ghostOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** P9d - /runs reads at a glance; the new commands are in the bot's menu. */
class TelegramRemoteTest {

    @Test
    fun `runs lists chats and workflows, and says when the agent is paused`() {
        assertEquals("Nothing is running.", runsSummary(0, emptyList(), paused = false))
        assertEquals(
            "💬 1 chat working\n⚙️ Morning sync (step 2 of 5)\n\n⏸ The agent is paused: /resume to go on.",
            runsSummary(1, listOf("Morning sync (step 2 of 5)"), paused = true),
        )
        val many = runsSummary(0, (1..10).map { "w$it" }, paused = false)
        assertTrue(many, many.endsWith("… and 2 more"))
    }

    @Test
    fun `the new commands are in the bot's menu`() {
        val names = TelegramBotService.BUILT_IN_COMMANDS.map { it.first }
        assertTrue(names.containsAll(listOf("screen", "runs", "pause", "resume", "pending")))
    }

    @Test
    fun `screen refuses while locked or on a sensitive screen`() {
        // /screen used to send whatever the phone showed: the lock screen's notifications, the
        // shade's codes, a password manager.
        assertEquals("🔒 The phone is locked: unlock it to use /screen.", screenCommandRefusal(locked = true, pkg = "com.whatsapp"))
        assertEquals(
            "📵 The notification shade is open (it can show codes), so no screenshot.",
            screenCommandRefusal(locked = false, pkg = "com.android.systemui"),
        )
        assertEquals(
            "📵 A password or code app is on screen, so no screenshot.",
            screenCommandRefusal(locked = false, pkg = "com.bitwarden"),
        )
        assertEquals(
            "📵 Can't tell which app is on screen, so no screenshot.",
            screenCommandRefusal(locked = false, pkg = null),
        )
        assertNull(screenCommandRefusal(locked = false, pkg = "com.whatsapp"))
    }

    @Test
    fun `the retry after a refused capture checks the screen again`() = runBlocking {
        // The retry comes 1.1 s later: the phone may have locked or opened a password app.
        val locked = "🔒 The phone is locked: unlock it to use /screen."
        var captures = 0
        val (shot, refusal) = captureScreenRechecked(
            capture = { captures++; RikkaAccessibilityService.ScreenshotOutcome.Failure("rate_limited") },
            refusal = { locked },
            wait = {},
        )
        assertNull(shot)
        assertEquals(locked, refusal)
        assertEquals("no second capture once it is refused", 1, captures)
    }

    @Test
    fun `the retry still captures when the screen stays fine`() = runBlocking {
        val success = RikkaAccessibilityService.ScreenshotOutcome.Success(ghostOf(Bitmap::class.java))
        val outcomes = ArrayDeque(listOf(RikkaAccessibilityService.ScreenshotOutcome.Failure("rate_limited"), success))
        var checks = 0
        val (shot, refusal) = captureScreenRechecked(
            capture = { outcomes.removeFirst() },
            refusal = { checks++; null },
            wait = {},
        )
        assertSame(success, shot)
        assertNull(refusal)
        assertEquals(1, checks)

        var firstChecks = 0
        captureScreenRechecked(capture = { success }, refusal = { firstChecks++; null }, wait = {})
        assertEquals("a first capture that worked needs no second check", 0, firstChecks)
    }
}
