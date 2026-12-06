package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets
import me.rerere.rikkahub.data.ai.tools.SensitiveTargets.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * What a press would hit is judged on the control itself, the same way by the approval probe and
 * by the tool right before it presses: its own text and description, a caption a few levels inside
 * it, or its view id. Before, a button picked by its id, by part of its label or with a glyph for
 * text pressed Send with no card.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PressTargetTest {

    private val chat = "com.example.chat"

    private fun node(
        text: String? = null,
        desc: String? = null,
        id: String? = null,
        clickable: Boolean = false,
        children: List<AccessibilityNodeInfo> = emptyList(),
    ): AccessibilityNodeInfo {
        @Suppress("DEPRECATION")
        val n = AccessibilityNodeInfo.obtain().apply {
            className = if (clickable) "android.widget.Button" else "android.widget.TextView"
            this.text = text
            contentDescription = desc
            viewIdResourceName = id
            isClickable = clickable
            isEnabled = true
        }
        children.forEach { shadowOf(n).addChild(it) }
        return n
    }

    @Test
    fun `a button known only by its view id is read by the id's own words`() {
        val send = node(id = "com.samsung.android.messaging:id/send_button", clickable = true)
        assertEquals(SensitiveTargets.Target(Kind.SEND, "send button", chat), pressTarget(send, chat, cautious = false))
        // The package in front would make it seven words, too long for a button.
        assertEquals("btn delete", idWords("com.example.chat:id/btn_delete"))
        assertEquals(Kind.DELETE, pressTarget(node(id = "com.example.chat:id/btn_delete", clickable = true), chat, cautious = false)?.kind)
        assertNull(pressTarget(node(id = "com.example.chat:id/photo_grid_item", clickable = true), chat, cautious = false))
    }

    @Test
    fun `a click by part of a label is judged on the element it lands on`() {
        // click_node by text, match=contains, value "Sen" lands on the "Send" button.
        assertTrue(selectorMatches("Send", "Sen", MATCH_CONTAINS))
        assertNull("the typed value alone names nothing", SensitiveTargets.classify("Sen"))
        assertEquals(Kind.SEND, pressTarget(node(text = "Send", clickable = true), chat, cautious = false)?.kind)
    }

    @Test
    fun `a control with no label of its own is read through its caption a few levels down`() {
        val caption = node(text = "Send")
        val button = node(clickable = true, children = listOf(node(children = listOf(caption))))
        assertEquals(SensitiveTargets.Target(Kind.SEND, "Send", chat), pressTarget(button, chat, cautious = false))
        // A clickable child is a control of its own: its "Delete" does not name the tile around it.
        val tile = node(clickable = true, children = listOf(node(text = "Delete", clickable = true), node(text = "Holiday photos")))
        assertNull(pressTarget(tile, chat, cautious = false))
        assertEquals(listOf("Holiday photos"), pressLabels(tile))
    }

    @Test
    fun `a glyph with a description is judged on the description`() {
        val arrow = node(text = "➤", desc = "Send", clickable = true)
        assertEquals(SensitiveTargets.Target(Kind.SEND, "Send", chat), pressTarget(arrow, chat, cautious = false))
        // A glyph alone is no words: harmless in a clean chat, unreadable in a cautious one.
        val bare = node(text = "➤", clickable = true)
        assertNull(pressTarget(bare, chat, cautious = false))
        assertEquals(Kind.UNREADABLE, pressTarget(bare, chat, cautious = true)?.kind)
    }

    @Test
    fun `a click is judged on the node it matched as well as the control it presses`() {
        val row = node(desc = "Message from Sam", clickable = true)
        val delete = node(text = "Delete")
        assertEquals(SensitiveTargets.Target(Kind.DELETE, "Delete", chat), pressTarget(row, chat, cautious = false, matched = delete))
        assertNull(pressTarget(row, chat, cautious = false))
    }

    @Test
    fun `in a cautious chat ok asks and a control with nothing to read asks`() {
        val ok = node(text = "OK", clickable = true)
        assertNull(pressTarget(ok, chat, cautious = false))
        assertEquals(SensitiveTargets.Target(Kind.CONFIRM, "OK", chat), pressTarget(ok, chat, cautious = true))
        val blank = node(clickable = true)
        assertNull(pressTarget(blank, chat, cautious = false))
        assertEquals(
            SensitiveTargets.Target(Kind.UNREADABLE, SensitiveTargets.UNREADABLE_LABEL, chat),
            pressTarget(blank, chat, cautious = true),
        )
        // An id is something to read: not unreadable, and not on either list.
        assertNull(pressTarget(node(id = "com.example.chat:id/avatar", clickable = true), chat, cautious = true))
        // A commitment anywhere wins over the wider list.
        assertEquals(Kind.DELETE, pressTarget(ok, chat, cautious = true, matched = node(text = "Delete"))?.kind)
    }

    @Test
    fun `a long press is read like a tap, at the point the tool presses`() {
        assertTrue("long_press" in PROBED_TOOLS)
        fun obj(json: String) = Json.parseToJsonElement(json).jsonObject
        // A negative x is not a point the tool presses: both fall back to the 0-999 grid.
        assertEquals(540 to 1201, tapPoint(obj("""{"x":-5,"y":10,"nx":500,"ny":500}"""), 1080, 2400))
        val px = tapPointPx(obj("""{"x":12.7,"y":30}"""), 1080, 2400)!!
        assertEquals(12.7, px.first, 0.0)
        assertEquals(12 to 30, tapPoint(obj("""{"x":12.7,"y":30}"""), 1080, 2400))
        assertNull(tapPointPx(obj("""{"x":12}"""), 1080, 2400))
    }
}
