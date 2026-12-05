package me.rerere.rikkahub.data.ai.memory

import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** M7h - the pool exports as readable Markdown; pasted notes are read a few lines at a time. */
class MemoryTransferTest {

    @Test
    fun `the export groups by kind and carries dates and marks, never insight summaries`() {
        val day = LocalDate.of(2026, 11, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val md = memoriesMarkdown(
            listOf(
                AssistantMemory(1, "User prefers plain paragraphs", createdAt = day, tags = "kind:preference"),
                AssistantMemory(2, "User lives in Berlin", createdAt = day, tags = "kind:fact,suspect:stale,home"),
                AssistantMemory(3, "User has a German exam", createdAt = day, tags = "kind:event,event:2026-11-27"),
                AssistantMemory(4, "Kamran: colleague, sends figures", createdAt = day, tags = "kind:insight"),
                AssistantMemory(5, "User plays chess", createdAt = day, pinned = true),
            ),
            title = "Memories",
            today = LocalDate.of(2026, 11, 20),
            zone = ZoneOffset.UTC,
        )
        assertTrue(md, md.startsWith("# Memories\n\nExported 2026-11-20 · 5 memories"))
        assertTrue(md, md.indexOf("## Preference") < md.indexOf("## Fact"))
        assertTrue(md, md.contains("- User lives in Berlin _(as of 2026-11-01, may be outdated, #home)_"))
        assertTrue(md, md.contains("- User has a German exam _(on 2026-11-27, as of 2026-11-01)_"))
        assertTrue(md, md.contains("## Other\n- User plays chess _(as of 2026-11-01, pinned)_"))
        assertFalse(md, md.contains("Kamran: colleague"))
    }

    @Test
    fun `pasted notes are read three lines at a time, bullets stripped`() {
        val pieces = importPieces("- I live in Baku\n\n* My sister is Nigar\n• I am allergic to peanuts\nI prefer short answers\n")
        assertEquals(listOf("I live in Baku\nMy sister is Nigar\nI am allergic to peanuts", "I prefer short answers"), pieces)
        assertEquals(IMPORT_MAX_PIECES, importPieces((1..200).joinToString("\n") { "fact $it" }).size)
        assertTrue(importPrompt("I live in Baku").contains("pasting notes about themselves"))
    }
}
