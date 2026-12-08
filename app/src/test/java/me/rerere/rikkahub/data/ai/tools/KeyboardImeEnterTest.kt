package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * keyboard_press_key is Enter only: the focused field's own IME action through accessibility
 * (Android 11+), with any keyboard. The companion-keyboard tools are gone.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KeyboardImeEnterTest {

    private fun press(args: String): String = runBlocking {
        (pressEnterTool().execute(Json.parseToJsonElement(args)).first() as UIMessagePart.Text).text
    }

    @Test
    fun `enter, its aliases and a call naming no key all count as Enter`() {
        listOf(null, "", "enter", "ENTER", " return ", "66", "search", "send", "done").forEach {
            assertTrue("$it", isEnterKey(it))
        }
        listOf("tab", "backspace", "escape", "a", "61").forEach { assertFalse(it, isEnterKey(it)) }
    }

    @Test
    fun `any other key is refused before anything is pressed`() {
        val out = press("""{"key":"tab"}""")
        assertTrue(out, out.contains("unsupported_key"))
    }

    @Test
    fun `without the accessibility service Enter says how to turn it on`() {
        val out = press("""{"key":"enter"}""")
        assertTrue(out, out.contains("AccessibilityService not active"))
        assertTrue(press("{}").contains("AccessibilityService not active"))
    }

    @Test
    fun `Enter asks every time and is the one keyboard tool left`() {
        assertTrue(pressEnterTool().needsApproval(Json.parseToJsonElement("{}")))
        assertTrue(ToolApprovalDefaults.requiresApproval("keyboard_press_key"))
        assertFalse(ToolApprovalDefaults.allowedUnattended("keyboard_press_key"))
        assertEquals(listOf("keyboard_press_key"), TOOL_POLICY_CLASSES.keys.filter { it.startsWith("keyboard_") })
    }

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
