package me.rerere.rikkahub.data.ai.tools

import me.rerere.workspace.WorkspaceTreeEntry
import me.rerere.workspace.WorkspaceTreeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Coverage for [40] G1/G2 pure helpers in WorkspaceTools.kt:
 * - [String.isOutsideWritableRoots]: the writable-root prefix check, including the ".." smuggle fix.
 * - [formatWorkspaceTree]: the workspace_read_folder model-facing text renderer.
 */
class WorkspaceToolsTest {

    private fun pathArg(path: String) = kotlinx.serialization.json.buildJsonObject {
        put("path", kotlinx.serialization.json.JsonPrimitive(path))
    }

    @Test
    fun `a write that becomes a standing instruction asks even in yolo`() {
        for (path in listOf("/workspace/AGENTS.md", "/workspace/sub/agents.md", "/root/.agents/notes.md", "/skills/x/SKILL.md", "/workspace/../root/.agents/x")) {
            assertTrue(path, workspaceCallWritesPromptFile("workspace_write_file", pathArg(path)))
        }
        assertTrue(workspaceCallWritesPromptFile("workspace_edit_file", pathArg("/workspace/AGENTS.md")))
        assertTrue(workspaceCallWritesPromptFile("workspace_create_folder", pathArg("/root/.agents")))
    }

    @Test
    fun `ordinary workspace writes and reads of prompt files are not singled out`() {
        assertFalse(workspaceCallWritesPromptFile("workspace_write_file", pathArg("/workspace/main.py")))
        assertFalse(workspaceCallWritesPromptFile("workspace_write_file", pathArg("/tmp/AGENTS.md.bak")))
        assertFalse(workspaceCallWritesPromptFile("workspace_read_file", pathArg("/workspace/AGENTS.md")))
    }

    @Test
    fun `clean path inside a writable root is not outside`() {
        assertFalse("/workspace/notes.txt".isOutsideWritableRoots())
        assertFalse("/tmp/scratch".isOutsideWritableRoots())
        assertFalse("/workspace".isOutsideWritableRoots())
    }

    @Test
    fun `writing into the live skill store asks`() {
        assertTrue("/skills/foo/SKILL.md".isOutsideWritableRoots())
        assertTrue("/skills".isOutsideWritableRoots())
    }

    @Test
    fun `writing an AGENTS md anywhere asks`() {
        // Every AGENTS.md in the workspace is read into each chat's system prompt, so writing
        // one is a standing instruction - the same reason /skills asks.
        assertTrue("/workspace/AGENTS.md".isOutsideWritableRoots())
        assertTrue("/workspace/project/agents.md".isOutsideWritableRoots())
        assertTrue("/tmp/AGENTS.md".isOutsideWritableRoots())
        assertFalse("/workspace/AGENTS.md.bak".isOutsideWritableRoots())
        assertFalse("/workspace/my-agents.md".isOutsideWritableRoots())
    }

    @Test
    fun `path outside every writable root is outside`() {
        assertTrue("/etc/passwd".isOutsideWritableRoots())
        assertTrue("/var/log/x".isOutsideWritableRoots())
    }

    @Test
    fun `dotdot smuggle attempt is treated as outside even with a writable prefix`() {
        assertTrue("/workspace/../etc/x".isOutsideWritableRoots())
        assertTrue("/tmp/../../etc/passwd".isOutsideWritableRoots())
    }

    @Test
    fun `formatWorkspaceTree renders empty directory`() {
        val text = formatWorkspaceTree("/workspace", WorkspaceTreeResult(entries = emptyList(), truncated = false))
        assertEquals("/workspace/ (empty)", text)
    }

    @Test
    fun `formatWorkspaceTree indents nested entries by depth`() {
        val result = WorkspaceTreeResult(
            entries = listOf(
                WorkspaceTreeEntry(path = "src", name = "src", isDirectory = true, sizeBytes = 0, depth = 1),
                WorkspaceTreeEntry(path = "src/a.txt", name = "a.txt", isDirectory = false, sizeBytes = 12, depth = 2),
                WorkspaceTreeEntry(path = "b.txt", name = "b.txt", isDirectory = false, sizeBytes = 3, depth = 1),
            ),
            truncated = false,
        )

        val text = formatWorkspaceTree("/workspace", result)

        assertEquals(
            """
            /workspace/
              src/
                a.txt (12 bytes)
              b.txt (3 bytes)
            """.trimIndent(),
            text,
        )
    }

    @Test
    fun `formatWorkspaceTree appends a truncation notice when capped`() {
        val result = WorkspaceTreeResult(
            entries = listOf(
                WorkspaceTreeEntry(path = "a.txt", name = "a.txt", isDirectory = false, sizeBytes = 1, depth = 1),
            ),
            truncated = true,
        )

        val text = formatWorkspaceTree("/workspace", result)

        assertTrue(text.contains("truncated"))
        assertTrue(text.endsWith("truncated: showing 1 entries; narrow the path for a complete listing)"))
    }

    @Test
    fun `wave 1, B6, upload shows only this conversation's attachments from the attachments folder`() {
        val dir = kotlin.io.path.createTempDirectory("b6").toFile()
        val upload = java.io.File(dir, "upload").apply { mkdirs() }
        val mine = java.io.File(upload, "a1.pdf").apply { writeText("x") }
        java.io.File(upload, "b2.pdf").writeText("other chat")
        val outside = java.io.File(dir, "secret.txt").apply { writeText("s") }
        val messages = listOf(
            me.rerere.ai.ui.UIMessage(
                role = me.rerere.ai.core.MessageRole.USER,
                parts = listOf(
                    me.rerere.ai.ui.UIMessagePart.Text("look"),
                    me.rerere.ai.ui.UIMessagePart.Document(url = mine.toURI().toString(), fileName = "a.pdf"),
                    me.rerere.ai.ui.UIMessagePart.Image(url = outside.toURI().toString()),
                    me.rerere.ai.ui.UIMessagePart.Image(url = "https://x.example/a.png"),
                ),
            ),
        )
        assertEquals(listOf("a1.pdf"), conversationUploads(messages, upload).map { it.name })
        dir.deleteRecursively()
    }
}
