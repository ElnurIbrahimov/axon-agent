package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResearchClaimGraphTest {
    private val sources = listOf(
        ResearchSource(id = "s1", title = "Paper", url = "https://arxiv.org/abs/1", domain = "arxiv.org"),
        ResearchSource(id = "s2", title = "Agency", url = "https://www.energy.gov/x", domain = "www.energy.gov"),
        ResearchSource(id = "s3", title = "Blog", url = "https://medium.com/x", domain = "medium.com"),
        ResearchSource(id = "s4", title = "Copy", url = "https://arxiv.org/abs/1v2", domain = "arxiv.org"),
    )
    private val facts = listOf(
        ResearchFact(id = "F1", sourceId = "s1", text = "A beats B by 4 points", quote = "q"),
        ResearchFact(id = "F2", sourceId = "s2", text = "A beats B", quote = "q"),
        ResearchFact(id = "F3", sourceId = "s3", text = "B beats A", quote = "q"),
        ResearchFact(id = "F4", sourceId = "s4", text = "A is cheaper", quote = "q", alsoIn = listOf("s1")),
    )

    @Test
    fun `claims parse with known fact ids only`() {
        val claims = parseClaimGraph(
            """{"claims":[{"text":"A outperforms B","importance":3,"support":["F1","F2","F9"],"against":["F3","F1"]},
              {"text":"A costs less","importance":7,"support":["F4"]},{"text":"x","support":["F1"]}]}""",
            setOf("F1", "F2", "F3", "F4"),
        )
        assertEquals(2, claims.size)
        assertEquals("C1", claims[0].id)
        assertEquals(listOf("F1", "F2"), claims[0].support)
        assertEquals(listOf("F3"), claims[0].against)
        assertEquals(3, claims[1].importance)
        assertTrue(parseClaimGraph("NONE", setOf("F1")).isEmpty())
    }

    @Test
    fun `primary sources count fully, forums least`() {
        assertEquals(1.0, sourceWeight("www.energy.gov"), 0.0)
        assertEquals(1.0, sourceWeight("arxiv.org"), 0.0)
        assertEquals(0.8, sourceWeight("en.wikipedia.org"), 0.0)
        assertEquals(0.4, sourceWeight("www.reddit.com"), 0.0)
        assertEquals(0.7, sourceWeight("example.com"), 0.0)
    }

    @Test
    fun `scoring counts each site once and marks disputes and single sources`() {
        val claims = scoreClaims(
            listOf(
                ResearchClaim("C1", "A outperforms B", 3, support = listOf("F1", "F2"), against = listOf("F3")),
                ResearchClaim("C2", "A costs less", 2, support = listOf("F4")),
                ResearchClaim("C3", "A outperforms B, say two sites", 2, support = listOf("F1", "F2")),
                ResearchClaim("C4", "nothing backs this", 1),
            ),
            facts,
            sources,
        )
        assertEquals(CLAIM_DISPUTED, claims[0].status)
        assertEquals(2.0 / (2.0 + 0.4 + 0.6), claims[0].confidence, 1e-9)
        // F4 and its restatement are both on arxiv.org: one site.
        assertEquals(CLAIM_SINGLE_SOURCE, claims[1].status)
        assertEquals(1.0 / 1.6, claims[1].confidence, 1e-9)
        assertEquals(CLAIM_CONSENSUS, claims[2].status)
        assertEquals(CLAIM_UNSUPPORTED, claims[3].status)

        // Important and weak first; settled claims are left alone.
        assertEquals(listOf("C1", "C2", "C4"), weakestClaims(claims).map { it.id })
    }

    @Test
    fun `follow-up searches parse and the skeptic is asked for`() {
        val prompt = claimQueriesPrompt("Is A better than B?", listOf(ResearchClaim("C1", "A outperforms B", 3, status = CLAIM_DISPUTED)))
        assertTrue(prompt.contains("prove the claim WRONG"))
        assertTrue(prompt.contains("C1 (importance 3, disputed): A outperforms B"))
        assertEquals(
            listOf("A vs B benchmark 2026", "A worse than B"),
            parseClaimQueries("""{"searches":[{"claim":"C1","query":"A vs B benchmark 2026","stance":"confirm"},{"claim":"C1","query":"A worse than B","stance":"refute"},{"query":"A vs B benchmark 2026"}]}"""),
        )
    }

    @Test
    fun `the claim map lists standing, confidence and fact markers`() {
        val map = claimMapSection(
            listOf(
                ResearchClaim("C1", "A outperforms B", 3, support = listOf("F1", "F2"), against = listOf("F3"), confidence = 0.667, status = CLAIM_DISPUTED),
                ResearchClaim("C2", "A costs less", 2, support = listOf("F4"), confidence = 0.625, status = CLAIM_SINGLE_SOURCE),
            ),
        )
        assertTrue(map, map.contains("## Claim map"))
        assertTrue(map, map.contains("- **Disputed** (67%) A outperforms B [F1][F2] - against: [F3]"))
        assertTrue(map, map.contains("- **Single source** (63%) A costs less [F4]"))
        assertEquals("", claimMapSection(emptyList()))
        assertFalse(claimStandingNote(emptyList()) != null)
    }
}
