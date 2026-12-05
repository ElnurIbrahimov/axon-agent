package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.ui.components.message.changedSteps
import me.rerere.rikkahub.ui.components.message.unconfirmedCount
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 2026-11-25 - a memory save showed "1 not confirmed" under the reply: memory_tool reported every
 * create/edit as `dispatched` although the store hands the saved record back. A save whose record
 * reads back from the store as saved is `verified`; one that cannot be read back stays `dispatched`.
 */
class MemoryToolEffectTest {

    private fun memoryTool(readBack: (suspend (Int) -> String?)? = null): me.rerere.ai.core.Tool {
        val stored = mutableMapOf<Int, String>()
        return buildMemoryTools(
            json = Json,
            onCreation = { content, _ -> AssistantMemory(id = 5, content = content).also { stored[it.id] = it.content } },
            onUpdate = { id, content -> AssistantMemory(id = id, content = content).also { stored[it.id] = it.content } },
            onDelete = { true },
            onSearch = { _, _ -> emptyList() },
            onReadBack = readBack ?: { id -> stored[id] },
        ).single { it.name == "memory_tool" }
    }

    private fun run(tool: me.rerere.ai.core.Tool, input: String): String = runBlocking {
        (tool.execute(Json.parseToJsonElement(input)).single() as UIMessagePart.Text).text
    }

    private fun effectOf(output: String): String? =
        Json.parseToJsonElement(output).jsonObject["effect"]?.jsonPrimitive?.content

    private val create = """{"action":"create","content":"User drinks tea"}"""

    @Test
    fun `a save whose record reads back as stored is verified`() {
        assertEquals(ToolEffect.VERIFIED, memorySaveEffect(AssistantMemory(id = 1, content = "a"), readBack = "a"))
        assertEquals("verified", effectOf(run(memoryTool(), create)))
        assertEquals("verified", effectOf(run(memoryTool(), """{"action":"edit","id":9,"content":"User drinks coffee"}""")))
    }

    @Test
    fun `a save that cannot be read back stays unconfirmed`() {
        assertEquals(ToolEffect.DISPATCHED, memorySaveEffect(AssistantMemory(id = 1, content = "a"), readBack = null))
        assertEquals(ToolEffect.DISPATCHED, memorySaveEffect(AssistantMemory(id = 1, content = "a"), readBack = "b"))
        assertEquals("gone after the save", "dispatched", effectOf(run(memoryTool { null }, create)))
        assertEquals("changed under it", "dispatched", effectOf(run(memoryTool { "something else" }, create)))
        assertEquals("unreadable", "dispatched", effectOf(run(memoryTool { error("db closed") }, create)))
    }

    @Test
    fun `a delete stays verified`() {
        assertEquals("verified", effectOf(run(memoryTool(), """{"action":"delete","id":3}""")))
    }

    @Test
    fun `the receipt does not count a confirmed memory save as unconfirmed`() {
        fun step(output: String) = UIMessagePart.Tool(
            toolCallId = "c1",
            toolName = "memory_tool",
            input = create,
            output = listOf(UIMessagePart.Text(output)),
            approvalState = ToolApprovalState.Approved,
        )
        val confirmed = changedSteps(listOf(step(run(memoryTool(), create))))
        assertEquals(1, confirmed.size)
        assertEquals(0, unconfirmedCount(confirmed))
        assertEquals(1, unconfirmedCount(changedSteps(listOf(step(run(memoryTool { null }, create))))))
    }
}
