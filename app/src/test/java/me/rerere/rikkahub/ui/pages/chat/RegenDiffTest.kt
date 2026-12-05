package me.rerere.rikkahub.ui.pages.chat

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/**
 * SOTA plan 4.3 - regenerate diff: word-diff truth table, last-answer extraction, and the
 * wiring pins (VM capture + bar/dialog in ChatPage + both locale strings).
 */
class RegenDiffTest {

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
    fun `identical text is one same-chunk`() {
        assertEquals(listOf(DiffChunk(DiffKind.SAME, "a b c")), wordDiff("a b c", "a b c"))
    }

    @Test
    fun `replacement marks removed then added around the shared context`() {
        val chunks = wordDiff("a b c", "a x c")
        assertEquals(DiffKind.SAME, chunks.first().kind)
        assertTrue(chunks.any { it.kind == DiffKind.REMOVED && it.text.contains("b") })
        assertTrue(chunks.any { it.kind == DiffKind.ADDED && it.text.contains("x") })
        assertEquals(DiffKind.SAME, chunks.last().kind)
    }

    @Test
    fun `pure insertion only adds`() {
        val chunks = wordDiff("a c", "a b c")
        assertFalse(chunks.any { it.kind == DiffKind.REMOVED })
        assertTrue(chunks.any { it.kind == DiffKind.ADDED && it.text.contains("b") })
    }

    @Test
    fun `blank edge cases`() {
        assertEquals(emptyList<DiffChunk>(), wordDiff("", ""))
        assertEquals(listOf(DiffChunk(DiffKind.ADDED, "x")), wordDiff("  ", "x"))
        assertEquals(listOf(DiffChunk(DiffKind.REMOVED, "x")), wordDiff("x", " "))
    }

    @Test
    fun `pathological inputs fall back to coarse diff`() {
        val old = (1..2000).joinToString(" ") { "w$it" }
        val new = (1..2000).joinToString(" ") { "v$it" }
        val chunks = wordDiff(old, new)
        assertEquals(2, chunks.size)
        assertEquals(DiffKind.REMOVED, chunks[0].kind)
        assertEquals(DiffKind.ADDED, chunks[1].kind)
    }

    @Test
    fun `last assistant text extraction`() {
        val convo = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(
                MessageNode(
                    messages = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("q")))),
                ),
                MessageNode(
                    messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("answer")))),
                ),
            ),
        )
        assertEquals("answer", lastAssistantText(convo))
        assertNull(lastAssistantText(null))
    }

    @Test
    fun `regen diff wiring is connected`() {
        val vm = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatVM.kt").readText().replace("\r\n", "\n")
        assertTrue(vm.contains("val regenDiff = MutableStateFlow<RegenDiff?>(null)"))
        assertTrue(vm.contains("lastAssistantText(conversation.value)"))
        // Both replace-paths capture: regenerate and edit-resend.
        assertTrue(vm.contains("private fun captureRegenDiff(previous: String?)"))
        assertTrue(vm.contains("captureRegenDiff(previous)"))
        assertTrue(vm.contains("captureRegenDiff(lastAssistantText(conversation.value))"))
        val page = repoFile("app/src/main/java/me/rerere/rikkahub/ui/pages/chat/ChatPage.kt").readText().replace("\r\n", "\n")
        assertTrue(page.contains("RegenDiffBar("))
        assertTrue(page.contains("RegenDiffDialog("))
        assertTrue(page.contains("vm.dismissRegenDiff()"))
        for (locale in listOf("values", "values-zh")) {
            val strings = repoFile("app/src/main/res/$locale/strings.xml").readText().replace("\r\n", "\n")
            for (key in listOf("chat_regen_diff_hint", "chat_regen_diff_view", "chat_regen_diff_title")) {
                assertTrue("$locale $key", strings.contains("name=\"$key\""))
            }
        }
    }
}