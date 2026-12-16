package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import me.rerere.rikkahub.data.ai.tools.ScreenTargetGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * T6: the window under a tap decides which app the tap lands in. During a screen change its root
 * can be unreadable for a moment; the cached foreground app is then the app before the change, so
 * the tap is refused instead of judged by it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenTargetResolveTest {

    @Suppress("DEPRECATION")
    private fun window(id: Int, root: String?, active: Boolean = true): AccessibilityWindowInfo =
        AccessibilityWindowInfo.obtain().also { window ->
            val shadow = shadowOf(window)
            shadow.setId(id)
            shadow.setBoundsInScreen(Rect(0, 0, 1080, 2400))
            shadow.setLayer(1)
            shadow.setActive(active)
            shadow.setType(AccessibilityWindowInfo.TYPE_APPLICATION)
            if (root != null) shadow.setRoot(AccessibilityNodeInfo.obtain().apply { packageName = root })
        }

    private fun target(windows: List<AccessibilityWindowInfo>, point: Pair<Int, Int>? = 500 to 500) =
        screenTargetIn(windows, point, null, "excp.rikkahub", { "com.whatsapp" }) { false }

    @Test
    fun `T6, a window whose root can't be read refuses the tap, the cached app is not asked`() {
        val unreadable = target(listOf(window(1, root = null)))
        assertNull(unreadable.packageName)
        assertEquals(ScreenTargetGuard.Reason.UNREADABLE, ScreenTargetGuard.reasonFor(unreadable))
        assertEquals(ScreenTargetGuard.Reason.UNREADABLE, ScreenTargetGuard.reasonFor(target(listOf(window(1, root = null)), point = null)))
    }

    @Test
    fun `the window's own app decides, and the cache only when no window is found`() {
        assertEquals("com.android.settings", target(listOf(window(1, "com.android.settings"))).packageName)
        assertEquals("com.whatsapp", target(emptyList()).packageName)
    }
}
