package me.rerere.rikkahub.ui.components.message

import java.io.File
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2026-10-10 program Phase 10 - plan step k maps to the k-th client tool round. */
class PlanToolLinkTest {

    private fun tool(id: String) = UIMessagePart.Tool(toolCallId = id, toolName = "t_$id", input = "{}")

    @Test
    fun `rounds count client tools in order and skip server tools`() {
        val parts = listOf(
            UIMessagePart.Text("intro"),
            tool("a"),
            tool("b"),
            UIMessagePart.Text("between"),
            UIMessagePart.ServerTool(toolCallId = "s", toolName = "server_x", status = me.rerere.ai.ui.ServerToolStatus.IN_PROGRESS),
            tool("c"),
        )
        val map = toolRoundIndexByCallId(parts.groupMessageParts())
        assertEquals(0, map["a"])
        assertEquals(1, map["b"])
        assertEquals(2, map["c"])
        assertTrue("s" !in map)
    }

    @Test
    fun `highlight plumbing is wired`() {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").exists()) break
            dir = dir.parentFile
        }
        val message = File(dir, "app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessage.kt").readText().replace("\r\n", "\n")
        assertTrue(message.contains("var selectedPlanStep by remember"))
        assertTrue(message.contains("var selectedPlanStep by remember"))
        assertTrue(message.contains("toolRoundByCallId[step.tool.toolCallId] == selectedPlanStep"))
        val tools = File(dir, "app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessageTools.kt").readText().replace("\r\n", "\n")
        assertTrue(tools.contains("highlighted: Boolean = false,"))
        assertTrue(tools.contains("MaterialTheme.colorScheme.primary, CircleShape"))
        val cot = File(dir, "app/src/main/java/me/rerere/rikkahub/ui/components/message/ChatMessageCot.kt").readText().replace("\r\n", "\n")
        assertTrue(cot.contains("fun toolRoundIndexByCallId("))
    }
}
