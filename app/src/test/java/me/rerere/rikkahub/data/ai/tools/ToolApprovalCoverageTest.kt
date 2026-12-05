package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-22 ten-lens L03-1 - the approval policy has to be a property of the FINAL tool set,
 * not of one factory.
 *
 * The bug this pins: `memory_tool` sits in [ToolApprovalDefaults.NO_ALWAYS_ALLOW] ("per-call
 * consent forever"), but it is built by [buildMemoryTools] and appended to the loop's list
 * AFTER `LocalTools.getTools` applied the policy map. It carried Tool's default
 * `needsApproval = { false }`, and the loop enforces on that flag - so the model could create,
 * edit and delete durable memory with no prompt at all.
 */
class ToolApprovalCoverageTest {

    private val json = Json

    private fun memoryTools(): List<Tool> = buildMemoryTools(
        json = json,
        onCreation = { _, _ -> error("not used") },
        onUpdate = { _, _ -> error("not used") },
        onDelete = { error("not used") },
        onSearch = { _, _ -> error("not used") },
    )

    @Test
    fun `memory_tool carries an approval flag at construction`() {
        val memoryTool = memoryTools().single { it.name == "memory_tool" }
        assertTrue(
            "memory_tool is NO_ALWAYS_ALLOW but its definition does not request approval",
            memoryTool.needsApproval(JsonNull),
        )
    }

    @Test
    fun `applying the policy to a final list gates every tool the policy gates`() {
        val resolved = memoryTools().withApprovalPolicy()
        for (tool in resolved) {
            if (ToolApprovalDefaults.requiresApproval(tool.name)) {
                assertTrue("${tool.name} should require approval", tool.needsApproval(JsonNull))
            }
        }
    }

    @Test
    fun `a policy-free tool keeps its own decision`() {
        val readOnly = Tool(
            name = "show_toast",
            description = "read only",
            parameters = { me.rerere.ai.core.InputSchema.Obj(properties = kotlinx.serialization.json.buildJsonObject { }) },
            execute = { emptyList() },
        )
        assertFalse(ToolApprovalDefaults.requiresApproval(readOnly.name))
        assertFalse(readOnly.withApprovalPolicy().needsApproval(JsonNull))
    }

    @Test
    fun `every shell command asks, even one that only reads`() {
        for (shell in listOf("termux_run_command", "shizuku_exec", "ssh_exec")) {
            val tool = Tool(name = shell, description = "", execute = { emptyList() }).withApprovalPolicy()
            for (command in listOf("ls", "git status", "git grep --no-index -O'sh -c id' -e . x")) {
                assertTrue("$shell '$command' should ask", tool.needsApproval(buildJsonObject { put("command", command) }))
            }
        }
    }

    @Test
    fun `the policy is applied idempotently`() {
        val once = memoryTools().withApprovalPolicy()
        val twice = once.withApprovalPolicy()
        assertEqualsShapes(once, twice)
    }

    private fun assertEqualsShapes(a: List<Tool>, b: List<Tool>) {
        assertTrue("tool names differ", a.map { it.name } == b.map { it.name })
        a.zip(b).forEach { (left, right) ->
            assertTrue(
                "${left.name} approval differs after a second application",
                left.needsApproval(JsonNull) == right.needsApproval(JsonNull),
            )
        }
    }
}
