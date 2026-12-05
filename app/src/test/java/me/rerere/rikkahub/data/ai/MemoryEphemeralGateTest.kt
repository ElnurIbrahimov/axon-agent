package me.rerere.rikkahub.data.ai

import me.rerere.rikkahub.testsupport.SourcePin
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * audit/2026-10-29 4.1 - an incognito conversation must not write durable memories.
 *
 * The post-turn extraction path refused from the start; the memory TOOL and the compaction
 * distillation did not. A fact stored from a private chat is recalled in every later turn, is
 * only detached (not deleted) when the chat is deleted, and is then dropped from backups - a
 * private chat leaking into the permanent pool.
 */
class MemoryEphemeralGateTest {

    @Test
    fun `a normal chat with memory enabled exposes the tools`() {
        assertTrue(memoryToolsAllowed(enableMemory = true, ephemeral = false))
    }

    @Test
    fun `an incognito chat exposes no memory tools even with memory enabled`() {
        assertFalse(memoryToolsAllowed(enableMemory = true, ephemeral = true))
    }

    @Test
    fun `a chat with memory off exposes nothing either way`() {
        assertFalse(memoryToolsAllowed(enableMemory = false, ephemeral = false))
        assertFalse(memoryToolsAllowed(enableMemory = false, ephemeral = true))
    }

    @Test
    fun `both memory writers consult the incognito flag`() {
        // The tool surface is gated by the function above; the distillation path is a service
        // coroutine a JVM test cannot drive, so it is pinned through SourcePin (which also
        // ignores commented-out code - a commented guard must not satisfy this).
        val aux = SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/chat/ChatAuxJobController.kt")
        val distill = aux.substringAfter("internal suspend fun distillMemoriesFromCompaction")
            .substringBefore("runCatching")
        assertTrue(
            "distillMemoriesFromCompaction must refuse an incognito conversation",
            distill.contains("isEphemeral) return"),
        )
        assertTrue(
            "the memory tools must be gated on the ephemeral flag",
            SourcePin.contains(
                SourcePin.text("app/src/main/java/me/rerere/rikkahub/data/ai/GenerationLoop.kt"),
                "memoryToolsAllowed(assistant.enableMemory, ephemeral)",
            ),
        )
        assertTrue(
            "the turn must be told it is incognito",
            SourcePin.contains(
                SourcePin.text("app/src/main/java/me/rerere/rikkahub/service/ChatService.kt"),
                "ephemeral = conversation.isEphemeral,",
            ),
        )
    }
}
