package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.db.entity.MemoryEntityRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** F10 - names in any alphabet, one key per person, and old keys brought in line. */
class EntityNamesTest {

    @Test
    fun `dotted capital I keys like the plain letter`() {
        assertEquals("ilqar", normalizeEntityName("İlqar"))
        assertEquals(normalizeEntityName("ilqar"), normalizeEntityName("İlqar"))
        assertEquals("şəbnəm", normalizeEntityName("Şəbnəm"))
        // A decomposed ş (s + cedilla) is the same name as the composed one.
        assertEquals(normalizeEntityName("Şəbnəm"), normalizeEntityName("Şəbnəm"))
    }

    @Test
    fun `names in any script and multi-word places are found`() {
        assertTrue("Şəbnəm" in extractEntityCandidates("Had lunch with Şəbnəm near the office"))
        assertTrue("Кирилл" in extractEntityCandidates("Called Кирилл about the contract"))
        assertTrue("İlqar" in extractEntityCandidates("Meeting İlqar tomorrow"))
        assertTrue("New York" in extractEntityCandidates("Flying to New York next month"))
    }

    private fun row(id: Long, scope: String, name: String, key: String) =
        MemoryEntityRow(id = id, assistantId = scope, name = name, normalizedName = key, createdAt = 0, updatedAt = 0)

    @Test
    fun `old keys are renamed or merged into the row that already has the right key`() {
        val plan = planEntityRekeys(
            listOf(
                row(1, "a", "İlqar", "i lqar"),
                row(2, "a", "Ilqar", "ilqar"),
                row(3, "a", "İlham", "i lham"),
                row(4, "b", "İlqar", "i lqar"),
                row(5, "a", "Baku", "baku"),
            ),
        )
        assertTrue(EntityRekey.Merge(from = 1, into = 2) in plan)
        assertTrue(EntityRekey.Rename(3, "ilham") in plan)
        assertTrue(EntityRekey.Rename(4, "ilqar") in plan)
        assertEquals(3, plan.size)
    }
}
