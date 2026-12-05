package me.rerere.rikkahub.service

import android.app.Application
import android.graphics.Rect
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import me.rerere.rikkahub.data.ai.tools.local.topWindowAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The Stop/Pause pill never showed with "display over other apps" off, so Stop, Pause, the owner's
 * tap-to-pause and the spoken stop did nothing. It now goes in through the accessibility service,
 * and a tap under it is judged by the app below, not refused as Axon's own screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AgentPillWindowTest {

    @Test
    fun `without the overlay permission the pill goes in through the accessibility service`() {
        assertEquals(
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            agentPillWindowType(serviceConnected = true, canDrawOverlays = false),
        )
        assertEquals(
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            agentPillWindowType(serviceConnected = true, canDrawOverlays = true),
        )
        assertEquals(
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            agentPillWindowType(serviceConnected = false, canDrawOverlays = true),
        )
        assertNull(agentPillWindowType(serviceConnected = false, canDrawOverlays = false))
    }

    @Test
    fun `a tap under the pill lands in the app below it`() {
        val app = window(AccessibilityWindowInfo.TYPE_APPLICATION, layer = 1, bounds = Rect(0, 0, 1080, 2400), pkg = "com.whatsapp")
        val pill = window(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, layer = 9, bounds = Rect(100, 150, 980, 290), pkg = OWN)
        val windows = listOf(app, pill)

        assertSame(app, topWindowAt(windows, 500, 200, OWN))
        assertSame(app, topWindowAt(windows, 500, 1200, OWN))
        // Another accessibility service's overlay is still what a tap there hits.
        assertSame(pill, topWindowAt(windows, 500, 200, "com.other.service"))
    }

    private fun window(type: Int, layer: Int, bounds: Rect, pkg: String): AccessibilityWindowInfo {
        @Suppress("DEPRECATION")
        val window = AccessibilityWindowInfo.obtain()
        @Suppress("DEPRECATION")
        val root = AccessibilityNodeInfo.obtain().apply { packageName = pkg }
        shadowOf(window).apply {
            setType(type)
            setLayer(layer)
            setBoundsInScreen(bounds)
            setRoot(root)
        }
        return window
    }

    private companion object {
        const val OWN = "excp.rikkahub.debug"
    }
}
