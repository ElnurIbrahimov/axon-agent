package me.rerere.rikkahub.ui.pages.entities

import java.time.LocalDate
import java.util.Locale
import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Premium batch 2 - People with faces: each row's count and "last mentioned" come from the
 * memories that name the person, and dates read "3 Mar", never "2026-03-03".
 */
class EntityFacesTest {

    private lateinit var saved: Locale

    @Before
    fun setUp() {
        saved = Locale.getDefault()
        Locale.setDefault(Locale.UK)
    }

    @After
    fun tearDown() {
        Locale.setDefault(saved)
    }

    @Test
    fun `a person's count and last mention come from their memories`() {
        val stats = entityStats(
            listOf(
                AssistantMemory(id = 1, content = "Ilqar lives in Baku", createdAt = 100L),
                AssistantMemory(id = 2, content = "Ilqar moved", createdAt = 50L, updatedAt = 300L),
                AssistantMemory(id = 3, content = "Ilqar, before provenance"),
            ),
        )
        assertEquals(3, stats.count)
        assertEquals("a rewrite counts as the newest mention", 300L, stats.lastMentionedAt)

        val unknown = entityStats(listOf(AssistantMemory(id = 4, content = "no dates")))
        assertEquals(1, unknown.count)
        assertNull(unknown.lastMentionedAt)
    }

    @Test
    fun `dates read as a day and a month, with the year only when it is not this one`() {
        val today = LocalDate.of(2026, 11, 23)
        val thisYear = personDay(LocalDate.of(2026, 3, 3), today)
        assertEquals("3 Mar", thisYear)
        assertFalse(thisYear.contains("2026-03-03"))

        val lastYear = personDay(LocalDate.of(2025, 3, 3), today)
        assertTrue(lastYear, lastYear.startsWith("3 Mar"))
        assertTrue(lastYear, lastYear.contains("2025"))
    }
}
