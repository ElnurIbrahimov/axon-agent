package me.rerere.rikkahub.data.ai.tools

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tool-search round - pins the wiring contract that pure unit tests cannot see:
 * the GenerationLoop gate, the OFF-path passthrough, the assistant default, and the
 * settings toggle. Read-the-source tests follow the repo's existing pattern (see
 * ParallelToolFlagsTest / ScreenContractTest) for cross-file structural invariants.
 */
class ToolSearchWiringTest {

    private fun source(relative: String): String {
        val candidates = listOf(File("src/main/java/$relative"), File("app/src/main/java/$relative"))
        return candidates.firstOrNull { it.isFile }?.readText()?.replace("\r\n", "\n")
            ?: error("could not locate $relative (tried $candidates)")
    }

    @Test
    fun `generation loop gates exposure on the assistant toggle and passes full list when off`() {
        val loop = source("me/rerere/rikkahub/data/ai/GenerationLoop.kt")
        assertTrue(
            "exposure must be gated on assistant.toolSearchEnabled",
            loop.contains("val toolsInternal = if (assistant.toolSearchEnabled) {"),
        )
        assertTrue(
            "OFF path must return the full list unchanged",
            // Any indentation: the step's tools are built in their own method of the turn.
            Regex("""\}\s*else\s*\{\s*toolsFull\s*\}""").containsMatchIn(loop),
        )
        assertTrue(
            "the shell-access truncation check must key off the full list, not the exposed one",
            loop.contains("val hasShellAccessForTruncation = toolsFull.any { it.name == \"workspace_shell\" }"),
        )
    }

    @Test
    fun `assistant defaults tool search on`() {
        // Every message used to ship every tool schema (about 35K tokens for "hey").
        assertTrue("toolSearchEnabled must default to true", me.rerere.rikkahub.data.model.Assistant().toolSearchEnabled)
    }

    @Test
    fun `assistant tool page exposes the toggle`() {
        val page = source("me/rerere/rikkahub/ui/pages/assistant/detail/AssistantLocalToolPage.kt")
        assertTrue(page.contains("assistant.toolSearchEnabled"))
        assertTrue(page.contains("R.string.assistant_page_local_tools_tool_search_title"))
    }
}
