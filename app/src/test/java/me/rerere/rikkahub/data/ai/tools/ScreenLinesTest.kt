package me.rerere.rikkahub.data.ai.tools

import android.app.Application
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.tools.local.diffScreens
import me.rerere.rikkahub.data.ai.tools.local.nodeLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** P4 - one short line per element, and an action reports only what it changed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ScreenLinesTest {

    @Test
    fun `an element is one line with its id, label, flags and bounds`() {
        @Suppress("DEPRECATION")
        val node = AccessibilityNodeInfo.obtain().apply {
            className = "android.widget.Button"
            text = "Send"
            contentDescription = "Send message"
            isClickable = true
            isEnabled = true
            setBoundsInScreen(Rect(10, 20, 110, 70))
        }
        assertEquals("""5:12 Button "Send" ~"Send message" [click] (10,20,110,70)""", nodeLine(node, "5:12"))
        @Suppress("DEPRECATION")
        val secret = AccessibilityNodeInfo.obtain().apply {
            className = "android.widget.EditText"
            text = "hunter2"
            isPassword = true
            isEditable = true
            isEnabled = true
            setBoundsInScreen(Rect(0, 0, 10, 10))
        }
        assertEquals("EditText [edit,password] (0,0,10,10)", nodeLine(secret, null))
    }

    @Test
    fun `the diff lists what appeared with fresh ids and what went, ignoring shifted ids`() {
        val before = listOf("""3:1 TextView "Inbox" (0,0,100,40)""", """3:2 Button "Compose" [click] (0,900,100,960)""")
        val after = listOf(
            """3:1 TextView "Inbox" (0,0,100,40)""",
            """3:2 EditText "To" [edit] (0,100,500,160)""",
            """3:3 Button "Send" [click] (400,40,500,90)""",
        )
        val diff = diffScreens(before, after)!!
        assertEquals(listOf("""3:2 EditText "To" [edit] (0,100,500,160)""", """3:3 Button "Send" [click] (400,40,500,90)"""), diff.getValue("added").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("""Button "Compose" [click] (0,900,100,960)"""), diff.getValue("removed").jsonArray.map { it.jsonPrimitive.content })
        assertNull("only ids shifted: nothing changed", diffScreens(listOf("""4:1 TextView "A" (0,0,1,1)"""), listOf("""4:7 TextView "A" (0,0,1,1)""")))
    }
}
