package me.rerere.rikkahub.data.ai

import java.io.File
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * deep-10 01-F1 - the volatile context block rides the WIRE copy of the request history
 * only. It used to be injected into the emit/persisted list while the provider calls sent
 * the un-injected copy: the model never saw fresh context and every turn persisted a
 * stale block. These tests pin the pure wire builder, its idempotence against previously
 * persisted blocks, the synthetic-system fallback, and the integration shape inside
 * GenerationLoop.generateInternal (source pins - driving the loop needs the Koin graph,
 * see GenerationLoopResumeToolSelectionTest's note).
 */
class ContextWireEmitTest {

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

    private fun user(text: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))
    private fun assistant(text: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))
    private fun system(text: String) = UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text(text)))

    private fun contextOccurrences(messages: List<UIMessage>): Int = messages.sumOf { message ->
        message.parts.filterIsInstance<UIMessagePart.Text>().sumOf { part ->
            Regex("<context>").findAll(part.text).count()
        }
    }

    @Test
    fun `wire carries the block on the last user message while the emit list stays clean`() {
        val internal = listOf(system("stable prefix"), user("q1"), assistant("a1"), user("q2"))
        val wire = buildWireMessages(internal, "MEMORY-BLOCK")

        assertEquals("no messages added or dropped on the tail path", internal.size, wire.size)
        assertEquals("the emit/persist list must stay clean", 0, contextOccurrences(internal))

        val lastUserParts = wire.last().parts
        val lead = lastUserParts.first() as UIMessagePart.Text
        assertTrue("block leads the last user message", lead.text.startsWith("<context>"))
        assertTrue(lead.text.contains("MEMORY-BLOCK"))
        assertTrue(
            "the user's own text survives behind the block",
            lastUserParts.drop(1).any { it is UIMessagePart.Text && it.text == "q2" },
        )
    }

    @Test
    fun `re-injecting replaces a previously persisted block instead of stacking`() {
        val stale = UIMessagePart.Text("<context>\nOLD-DATE OLD-MEMORY\n</context>\n\n")
        val internal = listOf(
            system("stable prefix"),
            user("q1"),
            assistant("a1"),
            UIMessage(role = MessageRole.USER, parts = listOf(stale, UIMessagePart.Text("q2"))),
        )

        val wire = buildWireMessages(internal, "FRESH-BLOCK")

        assertEquals("exactly one block on the wire", 1, contextOccurrences(wire))
        assertFalse("stale content must be replaced, not stacked", wire.toString().contains("OLD-MEMORY"))
        assertTrue(wire.toString().contains("FRESH-BLOCK"))
        assertEquals("the stored copy keeps its history untouched (wire-only strip)", 1, contextOccurrences(internal))
    }

    @Test
    fun `no user message appends a synthetic system tail carrying the block`() {
        val internal = listOf(system("stable prefix"), assistant("only"))
        val wire = buildWireMessages(internal, "MEMORY-BLOCK")

        // The filler user turn goes in front of the assistant (no provider takes an
        // assistant-first conversation), and the block rides a system tail.
        assertEquals(internal.size + 2, wire.size)
        assertEquals(MessageRole.USER, wire[1].role)
        val tail = wire.last()
        assertEquals(MessageRole.SYSTEM, tail.role)
        assertTrue(tail.isSynthetic)
        assertTrue(tail.parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("MEMORY-BLOCK") })
        assertEquals("original stays clean", 0, contextOccurrences(internal))
    }

    @Test
    fun `source pins - wire calls use the wire copy, the emit path never receives the block`() {
        val loop = repoFile("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt").readText().replace("\r\n", "\n")

        // audit/rooms P3 - pin the CALL, not its argument list: the helper gained a third
        // parameter (the room cue), and a literal single-line match turned an added parameter
        // into a "the wire copy is hand-built" failure.
        assertTrue(
            "wire copy built via the helper",
            Regex("""buildWireMessages\(\s*internalMessages,\s*volatileBlock""").containsMatchIn(loop),
        )
        assertTrue(
            "the room cue rides the wire copy (never the emit list)",
            Regex("""buildWireMessages\([^)]*room\?\.cue""").containsMatchIn(loop),
        )
        assertEquals(
            "both provider calls and both AI-log entries use wireMessages",
            4,
            Regex("messages = wireMessages").findAll(loop).count(),
        )
        assertFalse("the inverted target is gone", loop.contains("injectVolatileTail(messages,"))
        assertFalse("no call site sends the un-injected list", loop.contains("messages = internalMessages"))
        assertTrue(
            "streaming chunks persist the clean emit list",
            loop.contains("emittedMessages = streamChunkHandler.handle(emittedMessages, it)") &&
                loop.contains("onUpdateMessages(emittedMessages)"),
        )
        assertTrue(
            "the non-stream result persists the clean emit list",
            loop.contains("emittedMessages = emittedMessages.handleTextGenerationResult"),
        )
    }
}
