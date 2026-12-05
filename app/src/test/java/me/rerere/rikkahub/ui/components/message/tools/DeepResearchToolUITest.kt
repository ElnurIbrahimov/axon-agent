package me.rerere.rikkahub.ui.components.message.tools

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deep-research round 3e — pins the chat-card wiring: the renderer is registered under
 * the tool's name, shows the report + source trail, and the deep_research tool exists
 * with the same name (a rename on either side would silently fall back to the JSON view).
 */
class DeepResearchToolUITest {

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists() || File(dir, "settings.gradle").exists()) {
                return File(dir, relative)
            }
            dir = dir.parentFile
        }
        error("repo root not found")
    }

    @Test
    fun `renderer is registered for the deep_research tool name`() {
        val registry = repoFile("app/src/main/java/me/rerere/rikkahub/ui/components/message/tools/ToolUI.kt").readText().replace("\r\n", "\n")
        assertTrue(registry.contains("DeepResearchToolUI,"))

        val source = repoFile("app/src/main/java/me/rerere/rikkahub/ui/components/message/tools/BuiltinToolUIs.kt").readText().replace("\r\n", "\n")
        assertTrue(source.contains("override val toolName: String = \"deep_research\""))
        assertTrue(source.contains("R.string.chat_message_tool_deep_research"))
        assertTrue(source.contains("R.string.tool_ui_research_sources_header"))
        assertTrue(source.contains("R.string.tool_ui_research_summary"))
    }

    @Test
    fun `tool and renderer agree on the tool name`() {
        val tool = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/tools/ResearchTool.kt").readText().replace("\r\n", "\n")
        assertTrue(tool.contains("name = \"deep_research\""))
    }

    @Test
    fun `a card whose run row is gone stops showing it as running`() {
        // A missing row read as running: delete a finished run's history row and its card showed
        // "running" with a Stop button for good.
        fun row(status: String) = me.rerere.rikkahub.data.db.entity.ResearchRunEntity(
            id = "r", question = "q", status = status, createdAt = 1L, updatedAt = 1L,
        )
        val running = me.rerere.rikkahub.data.db.entity.ResearchRunEntity.STATUS_RUNNING
        val done = me.rerere.rikkahub.data.db.entity.ResearchRunEntity.STATUS_SUCCEEDED
        org.junit.Assert.assertEquals("still loading", true, cardRunning(RowLoad.Loading, live = false))
        org.junit.Assert.assertEquals(true, cardRunning(RowLoad.Loaded(row(running)), live = false))
        org.junit.Assert.assertEquals(false, cardRunning(RowLoad.Loaded(row(done)), live = false))
        org.junit.Assert.assertEquals("the row was deleted", false, cardRunning(RowLoad.Loaded(null), live = false))
        org.junit.Assert.assertEquals("a run that keeps no row (incognito) while it is live", true, cardRunning(RowLoad.Loaded(null), live = true))
    }
}
