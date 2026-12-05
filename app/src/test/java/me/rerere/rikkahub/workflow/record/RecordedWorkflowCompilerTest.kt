package me.rerere.rikkahub.workflow.record

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.workflow.model.TriggerSpec
import me.rerere.rikkahub.workflow.model.WorkflowJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** SOTA plan 5.3 - event -> workflow compilation + a serializer round-trip. */
class RecordedWorkflowCompilerTest {

    private fun ev(kind: String, pkg: String? = "com.example.app", by: String? = null, value: String? = null, text: String? = null, dir: String? = null) =
        ScreenRecorder.RecordedEvent(kind = kind, packageName = pkg, by = by, value = value, text = text, direction = dir)

    @Test
    fun `maps events to semantic actions with a manual trigger`() {
        val result = RecordedWorkflowCompiler.compile(
            events = listOf(
                ev(ScreenRecorder.KIND_FOREGROUND, pkg = "com.example.notes"),
                ev(ScreenRecorder.KIND_CLICK, by = "text", value = "New note"),
                ev(ScreenRecorder.KIND_TEXT, by = "view_id_resource_name", value = "com.example.notes:id/title", text = "Groceries"),
                ev(ScreenRecorder.KIND_SCROLL, dir = "down"),
            ),
            name = "Recorded test",
            authoringAssistantId = "assistant-1",
        )
        val def = result.definition!!
        assertEquals(4, result.actionCount)
        assertEquals(listOf("launch_app", "click_node", "set_text", "scroll"), def.actions.map { it.tool })
        assertEquals("com.example.notes", def.actions[0].args.jsonObject["package_name"]!!.jsonPrimitive.content)
        assertEquals("Groceries", def.actions[2].args.jsonObject["text"]!!.jsonPrimitive.content)
        assertEquals("assistant-1", def.authoringAssistantId)
        assertTrue(def.trigger is TriggerSpec.Manual)
    }

    @Test
    fun `dedupes identical consecutive actions and skips junk`() {
        val result = RecordedWorkflowCompiler.compile(
            events = listOf(
                ev(ScreenRecorder.KIND_CLICK, by = "text", value = "Send"),
                ev(ScreenRecorder.KIND_CLICK, by = "text", value = "Send"),
                ev(ScreenRecorder.KIND_CLICK, by = null, value = null),
                ev(ScreenRecorder.KIND_FOREGROUND, pkg = "com.android.systemui"),
                ev("mystery"),
            ),
            name = "x",
            authoringAssistantId = null,
        )
        assertEquals(1, result.actionCount)
        assertEquals(4, result.skipped)
    }

    @Test
    fun `repeated scrolls stay separate and taps check their app and wait for it`() {
        val result = RecordedWorkflowCompiler.compile(
            events = List(3) { ev(ScreenRecorder.KIND_SCROLL, dir = "down") } +
                ev(ScreenRecorder.KIND_CLICK, pkg = "com.android.settings", by = "text", value = "Battery"),
            name = "x",
            authoringAssistantId = null,
        )
        val actions = result.definition!!.actions
        assertEquals(listOf("scroll", "scroll", "scroll", "click_node"), actions.map { it.tool })
        val click = actions.last().args
        assertEquals("com.android.settings", click["package_name"]!!.jsonPrimitive.content)
        assertEquals(RecordedWorkflowCompiler.FIND_WAIT_MS.toString(), click["wait_ms"]!!.jsonPrimitive.content)
    }

    @Test
    fun `empty recordings compile to null`() {
        val result = RecordedWorkflowCompiler.compile(emptyList(), "x", null)
        assertNull(result.definition)
    }

    @Test
    fun `definition survives the workflow serializer round-trip`() {
        val result = RecordedWorkflowCompiler.compile(
            events = listOf(ev(ScreenRecorder.KIND_CLICK, by = "content_description", value = "Compose")),
            name = "Round trip",
            authoringAssistantId = "a1",
        )
        val def = result.definition!!
        val decoded = WorkflowJson.parseStored(WorkflowJson.encode(def))
        assertEquals(def, decoded)
    }
}
