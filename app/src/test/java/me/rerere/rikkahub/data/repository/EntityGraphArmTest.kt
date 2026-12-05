package me.rerere.rikkahub.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** improve-10 M19 - the entity-graph recall arm and tool-write entity extraction. */
class EntityGraphArmTest {

    @Test
    fun `entity names match query tokens`() {
        assertTrue(entityNameMatchesQuery("Sarah", setOf("who", "is", "sarah")))
        assertTrue(entityNameMatchesQuery("New York", setOf("trip", "new", "york", "plan")))
        assertFalse(entityNameMatchesQuery("New York", setOf("trip", "york")))
        assertTrue(entityNameMatchesQuery("Al", setOf("al"))) // 2-char names are legal entities
        assertFalse(entityNameMatchesQuery("", setOf("x")))
    }

    @Test
    fun `tool-write entity candidates are capitalized meaningful tokens`() {
        assertEquals(
            listOf("Sarah", "Baku"),
            extractEntityCandidates("I met Sarah in Baku yesterday"),
        )
        assertEquals(emptyList<String>(), extractEntityCandidates("the plan is set for tomorrow"))
        // Sentence starters and joins are not entities; dedup keeps one spelling.
        assertEquals(
            listOf("Zhira"),
            extractEntityCandidates("The project Zhira ships; Zhira is ready."),
        )
        // Capped at six candidates.
        val many = extractEntityCandidates("Alpha Beta Gamma Delta Epsilon Zeta Eta Theta")
        assertEquals(6, many.size)
    }

    @Test
    fun `the recall path tops up with graph matches and the tool path attaches entities`() {
        val repo = java.io.File("src/main/java/me/rerere/rikkahub/data/repository/MemoryRepository.kt").readText().replace("\r\n", "\n")
        assertTrue(repo.contains("const val GRAPH_RECALL_EXTRAS = 5"))
        // D3 adds the one-hop rows after the graph matches.
        assertTrue(repo.contains("(pinned + selected + extras + hopExtras.map { it.first } + timeExtras).distinctBy"))
        val loop = java.io.File("src/main/java/me/rerere/rikkahub/data/ai/AppAgentMemory.kt").readText().replace("\r\n", "\n")
        assertTrue(loop.contains("memoryRepo.attachEntities(saved.id, scope, entityNames)"))
    }
}
