package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.tools.ScreenReadGrants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FindNodeToolTest {

    /**
     * T9: a find_node the 8-hour app grant alone approved reads the granted app's window only, as
     * read_window_tree does: another app in front is refused and the next call asks him.
     */
    @Test
    fun `T9, find_node under an app grant reads only the granted app's window`() {
        val conversation = "t9-find-node"
        ScreenReadGrants.record(conversation, "find_node", "com.example.chat")
        try {
            assertNull(findNodeWindowRefusal(conversation, null, "com.example.chat"))
            val refused = findNodeWindowRefusal(conversation, null, "com.example.bank")
            assertEquals("wrong_foreground_app", refused?.get("error")?.jsonPrimitive?.content)
            assertEquals("com.example.bank", refused?.get("current")?.jsonPrimitive?.content)
            assertNotNull("a package_name of another app does not widen the grant", findNodeWindowRefusal(conversation, "com.example.bank", "com.example.bank"))
        } finally {
            ScreenReadGrants.record(conversation, "find_node", null)
        }
        // Approved any other way (his tap, YOLO, a chat grant): only the package_name it asked for is checked.
        assertNull(findNodeWindowRefusal(conversation, null, "com.example.bank"))
        assertNotNull(findNodeWindowRefusal(conversation, "com.example.chat", "com.example.bank"))
        assertNull(findNodeWindowRefusal(null, "com.example.chat", "com.example.chat"))
    }

    @Test
    fun `find_node rejects bad by value`() {
        val tool = findNodeTool()
        val result = execTool(tool, """{"by":"class","value":"FooView"}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }

    @Test
    fun `find_node rejects missing value`() {
        val tool = findNodeTool()
        val result = execTool(tool, """{"by":"text"}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }

    @Test
    fun `find_node hits service-not-active when offline`() {
        val tool = findNodeTool()
        val result = execTool(tool, """{"by":"text","value":"OK"}""")
        assertTrue(
            "expected service-not-active envelope, got: $result",
            result.contains("AccessibilityService not active")
        )
    }

    @Test
    fun `click_node rejects negative nth`() {
        val tool = clickNodeTool()
        val result = execTool(tool, """{"by":"text","value":"OK","nth":-1}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }

    @Test
    fun `click_node rejects bad by`() {
        val tool = clickNodeTool()
        val result = execTool(tool, """{"by":"id","value":"x"}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }

    @Test
    fun `click_node rejects malformed node_id`() {
        val tool = clickNodeTool()
        val result = execTool(tool, """{"node_id":"garbage"}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
        assertTrue("error should name node_id, got: $result", result.contains("node_id"))
    }

    @Test
    fun `click_node with neither node_id nor selector errors`() {
        val tool = clickNodeTool()
        val result = execTool(tool, """{}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }

    @Test
    fun `click_node with valid node_id but offline service returns not-active`() {
        val tool = clickNodeTool()
        val result = execTool(tool, """{"node_id":"1:2"}""")
        assertTrue(
            "expected service-not-active envelope, got: $result",
            result.contains("AccessibilityService not active")
        )
    }

    @Test
    fun `set_text rejects malformed node_id`() {
        val tool = setTextTool()
        val result = execTool(tool, """{"node_id":"1:0","text":"hi"}""")
        assertTrue("expected error envelope, got: $result", result.contains("\"error\""))
    }
}
