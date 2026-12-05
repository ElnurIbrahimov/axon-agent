package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import android.view.accessibility.AccessibilityNodeInfo
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * keyboard_press_key could only press Enter through the agent keyboard; with Samsung Keyboard or
 * Gboard a search box could not be submitted. Enter now falls back to the focused field's own
 * IME action through accessibility (Android 11+).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KeyboardImeEnterTest {

    private fun field(editable: Boolean = true, password: Boolean = false): AccessibilityNodeInfo {
        @Suppress("DEPRECATION")
        return AccessibilityNodeInfo.obtain().apply {
            className = "android.widget.EditText"
            isEditable = editable
            isPassword = password
        }
    }

    @Test
    fun `enter presses the focused field's action key without the agent keyboard`() {
        val search = field()
        val result = imeEnterOnFocused(search)
        assertNotNull(result)
        assertTrue(
            shadowOf(search).performedActions.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id),
        )
        assertTrue((result!!.first() as UIMessagePart.Text).text.contains("accessibility_ime_enter"))
    }

    @Test
    fun `no focused field, a label or a password field is not pressed`() {
        assertNull(imeEnterOnFocused(null))
        assertNull(imeEnterOnFocused(field(editable = false)))
        val secret = field(password = true)
        assertNull(imeEnterOnFocused(secret))
        assertTrue(shadowOf(secret).performedActions.isEmpty())
    }
}
