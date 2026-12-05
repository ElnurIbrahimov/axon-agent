package me.rerere.rikkahub.data.ai.tools.local

import android.app.Application
import android.view.accessibility.AccessibilityNodeInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A node_id is "window:preorder index". A list that loads or a new chat row shifts every index
 * after it while the window stays, so an old id resolved to a different element and was clicked
 * with no error. The id is now checked against what it pointed at when the model was given it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class StaleNodeIdTest {

    @After
    fun tearDown() = NodeIdLedger.clear()

    private fun node(cls: String, text: String? = null, desc: String? = null, editable: Boolean = false): AccessibilityNodeInfo {
        @Suppress("DEPRECATION")
        return AccessibilityNodeInfo.obtain().apply {
            className = cls
            this.text = text
            contentDescription = desc
            isEditable = editable
        }
    }

    @Test
    fun `an id that now holds a different element is stale`() {
        NodeIdLedger.remember("5:12", nodeFingerprint(node("android.widget.Button", text = "Reply")))
        assertFalse(NodeIdLedger.matches("5:12", nodeFingerprint(node("android.widget.Button", text = "Delete"))))
        assertTrue(NodeIdLedger.matches("5:12", nodeFingerprint(node("android.widget.Button", text = "Reply"))))
    }

    @Test
    fun `an id never handed out is not judged`() {
        assertTrue(NodeIdLedger.matches("7:3", nodeFingerprint(node("android.widget.Button", text = "Send"))))
    }

    @Test
    fun `typing into a field does not make its id stale`() {
        val before = nodeFingerprint(node("android.widget.EditText", text = "", editable = true))
        val after = nodeFingerprint(node("android.widget.EditText", text = "salam", editable = true))
        assertEquals(before, after)
        assertNotEquals(
            nodeFingerprint(node("android.widget.TextView", text = "Wi-Fi")),
            nodeFingerprint(node("android.widget.TextView", text = "Bluetooth")),
        )
    }

    @Test
    fun `a recently checked id survives 4,000 newer ones`() {
        // The ledger used to forget every id at once when it filled, so a long screen session
        // lost the very ids the model was about to act on and stale clicks went through again.
        val reply = nodeFingerprint("android.widget.Button", null, "Reply", null, editable = false)
        val delete = nodeFingerprint("android.widget.Button", null, "Delete", null, editable = false)
        NodeIdLedger.remember("5:12", reply)
        for (i in 1..4_000) {
            NodeIdLedger.remember("9:$i", nodeFingerprint("android.widget.TextView", null, "row $i", null, editable = false))
            if (i % 1_000 == 0) assertFalse("checked at $i", NodeIdLedger.matches("5:12", delete))
        }
        assertFalse("still remembered, so a shifted id is still caught", NodeIdLedger.matches("5:12", delete))
    }

    @Test
    fun `the least recently used id is the one that goes`() {
        val reply = nodeFingerprint("android.widget.Button", null, "Reply", null, editable = false)
        val delete = nodeFingerprint("android.widget.Button", null, "Delete", null, editable = false)
        NodeIdLedger.remember("5:12", reply)
        for (i in 1..4_000) NodeIdLedger.remember("9:$i", nodeFingerprint("android.widget.TextView", null, "row $i", null, editable = false))
        assertTrue("an id nobody checked again is forgotten first", NodeIdLedger.matches("5:12", delete))
        assertFalse(NodeIdLedger.matches("9:4000", delete))
    }
}
