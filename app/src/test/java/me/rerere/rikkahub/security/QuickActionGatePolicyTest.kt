package me.rerere.rikkahub.security

import android.app.Application
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import me.rerere.rikkahub.ACTION_ASK_CLIPBOARD
import me.rerere.rikkahub.ACTION_OPEN_BACKUP
import me.rerere.rikkahub.ACTION_SCREEN_CONTEXT
import me.rerere.rikkahub.ACTION_VOICE
import me.rerere.rikkahub.QuickActionGatewayActivity
import me.rerere.rikkahub.QuickActionHandoff
import me.rerere.rikkahub.RouteActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The exported quick-action gate (security round P3-1), as behaviour: another app can't fire
 * screen capture, clipboard reads, voice or private pages through RouteActivity; this app's own
 * surfaces (the in-process nonce) and trusted callers can; share and process-text stay open;
 * screen context refuses a locked phone; the own-surface trampoline is not exported.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class QuickActionGatePolicyTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test
    fun `another app is refused every gated action`() {
        assertTrue(QUICK_ACTION_GATED.size >= 10)
        QUICK_ACTION_GATED.forEach { action ->
            assertTrue(action, quickActionRefused(action, ownSurfaceLaunch = false, trustedCaller = false))
        }
    }

    @Test
    fun `own surfaces and trusted callers pass`() {
        QUICK_ACTION_GATED.forEach { action ->
            assertFalse(action, quickActionRefused(action, ownSurfaceLaunch = true, trustedCaller = false))
            assertFalse(action, quickActionRefused(action, ownSurfaceLaunch = false, trustedCaller = true))
        }
    }

    @Test
    fun `share, process text and plain launches stay open to everyone`() {
        listOf(Intent.ACTION_SEND, Intent.ACTION_PROCESS_TEXT, Intent.ACTION_MAIN, null).forEach { action ->
            assertFalse("$action", quickActionRefused(action, ownSurfaceLaunch = false, trustedCaller = false))
        }
    }

    @Test
    fun `the risky actions are among the gated ones`() {
        listOf(ACTION_SCREEN_CONTEXT, ACTION_ASK_CLIPBOARD, ACTION_VOICE, ACTION_OPEN_BACKUP).forEach {
            assertTrue(it, it in QUICK_ACTION_GATED)
        }
    }

    @Test
    fun `a forged or replayed nonce does not open a gated action`() {
        val nonce = QuickActionHandoff.arm(ACTION_SCREEN_CONTEXT)
        val forged = QuickActionHandoff.claim(ACTION_SCREEN_CONTEXT, "forged")
        assertTrue(quickActionRefused(ACTION_SCREEN_CONTEXT, forged, trustedCaller = false))
        assertFalse(quickActionRefused(ACTION_SCREEN_CONTEXT, QuickActionHandoff.claim(ACTION_SCREEN_CONTEXT, nonce), trustedCaller = false))
        val replay = QuickActionHandoff.claim(ACTION_SCREEN_CONTEXT, nonce)
        assertTrue("single-shot", quickActionRefused(ACTION_SCREEN_CONTEXT, replay, trustedCaller = false))
    }

    @Test
    fun `screen context refuses a locked phone`() {
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val shadow = shadowOf(keyguard)
        shadow.setKeyguardLocked(false)
        shadow.setIsDeviceLocked(false)
        assertFalse(keyguard.blocksScreenContext())
        shadow.setKeyguardLocked(true)
        assertTrue("keyguard showing", keyguard.blocksScreenContext())
        shadow.setKeyguardLocked(false)
        shadow.setIsDeviceLocked(true)
        assertTrue("device locked", keyguard.blocksScreenContext())
        assertFalse("no keyguard service", (null as KeyguardManager?).blocksScreenContext())
    }

    @Test
    fun `the own-surface trampoline is not exported, the router is`() {
        val pm = app.packageManager
        assertFalse(pm.getActivityInfo(ComponentName(app, QuickActionGatewayActivity::class.java), 0).exported)
        assertTrue(pm.getActivityInfo(ComponentName(app, RouteActivity::class.java), 0).exported)
    }
}
