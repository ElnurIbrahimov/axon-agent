package me.rerere.rikkahub.workflow

import java.io.File
import me.rerere.rikkahub.workflow.model.WAIT_ACTION_TOOL
import me.rerere.rikkahub.workflow.record.RecordedWorkflowCompiler
import me.rerere.rikkahub.workflow.record.ScreenRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M43/M44 - the wait primitive, per-action resilience, gap synthesis. */
class WorkflowWaitsTest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) return File(dir, relative)
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    private fun click(by: String, value: String, atMs: Long) =
        ScreenRecorder.RecordedEvent(kind = ScreenRecorder.KIND_CLICK, by = by, value = value, atMs = atMs)

    @Test
    fun `recorded pauses become waits between steps`() {
        val result = RecordedWorkflowCompiler.compile(
            events = listOf(
                click("text", "Open settings", atMs = 0),
                click("text", "Wi-Fi", atMs = 4_000),      // 4s pause -> wait 4s
                click("text", "Advanced", atMs = 4_600),   // 0.6s -> no wait
                click("text", "MAC address", atMs = 34_600), // 30s -> capped at 20s
            ),
            name = "demo",
            authoringAssistantId = null,
        )
        val actions = result.definition!!.actions
        assertEquals(
            listOf("click_node", "wait", "click_node", "click_node", "wait", "click_node"),
            actions.map { it.tool },
        )
        assertEquals("4.0", actions[1].args["seconds"]?.toString()?.trim('"'))
        assertEquals("20.0", actions[4].args["seconds"]?.toString()?.trim('"'))
    }

    @Test
    fun `consecutive waits are never doubled`() {
        val result = RecordedWorkflowCompiler.compile(
            events = listOf(
                click("text", "A", atMs = 0),
                click("text", "B", atMs = 5_000),
                click("text", "C", atMs = 9_000),
            ),
            name = "demo",
            authoringAssistantId = null,
        )
        val tools = result.definition!!.actions.map { it.tool }
        assertFalse(tools.windowed(2).any { it[0] == WAIT_ACTION_TOOL && it[1] == WAIT_ACTION_TOOL })
    }

    @Test
    fun `the wait primitive and resilience fields are wired`() {
        val model = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/model/Workflow.kt").readText().replace("\r\n", "\n")
        assertTrue(model.contains("const val WAIT_ACTION_TOOL"))
        assertTrue(model.contains("val retry: Int = 0"))
        assertTrue(model.contains("val onError: String? = null"))

        val engine = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/execution/WorkflowEngine.kt").readText().replace("\r\n", "\n")
        assertTrue(engine.contains("WAIT_ACTION_TOOL"))
        assertTrue(engine.contains("action.retry.coerceIn(0, 3) + 1"))
        assertTrue(engine.contains("action.onError == \"continue\""))

        val json = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/model/WorkflowJson.kt").readText().replace("\r\n", "\n")
        assertTrue(json.contains("toolName !in STEP_PRIMITIVES") && json.contains("WAIT_ACTION_TOOL,"))

        val sheet = repoFile("app/src/main/java/me/rerere/rikkahub/workflow/ui/RecordWorkflowSheet.kt").readText().replace("\r\n", "\n")
        assertTrue(sheet.contains("record_step_insert_wait"))
        assertTrue(sheet.contains("editableActions"))
        assertTrue(sheet.contains("definition.copy(actions = editableActions)"))
    }
}
