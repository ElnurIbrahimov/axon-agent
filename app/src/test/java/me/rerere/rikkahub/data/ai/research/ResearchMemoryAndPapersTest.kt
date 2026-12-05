package me.rerere.rikkahub.data.ai.research

import java.time.ZoneId
import me.rerere.rikkahub.data.db.entity.ResearchRunEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResearchMemoryAndPapersTest {
    private val report = """
        ## Answer
        Model A leads on reasoning benchmarks [citation,arxiv.org](s1). It costs more.

        ## Details
        More text.

        ## Claim map
        - **Consensus** (77%) A leads on reasoning [citation,arxiv.org](s1)[citation,energy.gov](s2)
        - **Disputed** (55%) A is cheaper per token [citation,medium.com](s3)
    """.trimIndent()

    private fun run(id: String, question: String, createdAt: Long, status: String = ResearchRunEntity.STATUS_SUCCEEDED, md: String? = report) =
        ResearchRunEntity(id = id, question = question, status = status, reportMd = md, createdAt = createdAt, updatedAt = createdAt)

    @Test
    fun `questions match on content words, not filler`() {
        assertEquals(1.0, questionOverlap("What is the best open model for coding?", "best open model for coding"), 1e-9)
        assertTrue(questionOverlap("open model coding", "weather in Baku") == 0.0)
    }

    @Test
    fun `the earlier report is the newest close match, digested from its claim map`() {
        val runs = listOf(
            run("old", "best open model for coding", createdAt = 1_000),
            run("new", "Which open model is best for coding?", createdAt = 2_000_000_000_000),
            run("failed", "best open model for coding", createdAt = 3_000_000_000_000, status = ResearchRunEntity.STATUS_FAILED),
            run("self", "best open model for coding", createdAt = 4_000_000_000_000),
            run("other", "weather in Baku", createdAt = 5_000_000_000_000),
        )
        val prior = pickPriorReport(runs, "best open model for coding", excludeId = "self", zone = ZoneId.of("UTC"))!!
        assertEquals("new", prior.runId)
        assertEquals("2033-05-18", prior.date)
        assertTrue(prior.digest, prior.digest.startsWith("- **Consensus** (77%) A leads on reasoning"))
        assertFalse(prior.digest, prior.digest.contains("citation"))
        val note = priorReportNote(prior)
        assertTrue(note, note.contains("'## What changed since 2033-05-18'") && note.contains("No material change."))
    }

    @Test
    fun `a report says whether anything changed`() {
        assertNull(reportChanged(report))
        assertEquals(false, reportChanged("## Answer\nx\n\n## What changed since 2026-10-30\nNo material change.\n\n## More"))
        assertEquals(true, reportChanged("## Answer\nx\n\n## What changed since 2026-10-30\nModel B overtook A [citation,x](s1)."))
    }

    @Test
    fun `the spoken summary is the answer without markup`() {
        assertEquals("Model A leads on reasoning benchmarks. It costs more.", spokenSummary(report))
        assertNull(spokenSummary("no sections here"))
    }

    private fun source(id: String, domain: String, read: Boolean = true) =
        ResearchSource(id = id, title = "Paper $id | v2", url = "https://$domain/$id", domain = domain, text = if (read) "MoE with top-2 routing reached +3 BLEU on C4." else null)

    @Test
    fun `paper mode compares read papers in a table`() {
        assertTrue(isPaperSource(source("p1", "arxiv.org")))
        assertTrue(isPaperSource(source("p2", "www.nature.com")))
        assertFalse(isPaperSource(source("p3", "arxiv.org", read = false)))
        assertFalse(isPaperSource(source("p4", "medium.com")))

        val card = parsePaperCard("""{"task":"routing","method":"MoE | top-2","data":"C4","results":"+3 BLEU","limitations":"not stated","code":"github.com/x"}""", "p1")!!
        assertEquals("MoE | top-2", card.method)
        assertNull(parsePaperCard("nothing useful", "p1"))

        val table = paperComparisonSection(
            listOf(card, card.copy(sourceId = "p2", task = "")),
            listOf(source("p1", "arxiv.org"), source("p2", "nature.com")),
        )
        assertTrue(table, table.contains("## Papers compared"))
        assertTrue(table, table.contains("| Paper p1 / v2 [citation,arxiv.org](p1) | routing | MoE / top-2 | C4 | +3 BLEU | not stated | github.com/x |"))
        assertTrue(table, table.contains("| Paper p2 / v2 [citation,nature.com](p2) | - |"))
        assertEquals("", paperComparisonSection(listOf(card), listOf(source("p1", "arxiv.org"))))
    }

    @Test
    fun `a number the paper never states is left out of the table`() {
        // The cells were the model's summary and read like verified results; a number it got
        // wrong (or invented) sat in the table next to a citation of the paper.
        val p1 = ResearchSource(id = "p1", title = "A", url = "https://arxiv.org/p1", domain = "arxiv.org", text = "We reach 97.3% accuracy on ImageNet.")
        val p2 = ResearchSource(id = "p2", title = "B", url = "https://arxiv.org/p2", domain = "arxiv.org", text = "Results are in the appendix.")
        val table = paperComparisonSection(
            listOf(
                PaperCard("p1", "classification", "ViT", "ImageNet", "97.3% accuracy", "", ""),
                PaperCard("p2", "classification", "CNN", "ImageNet", "99.1% accuracy", "", ""),
            ),
            listOf(p1, p2),
        )
        assertTrue(table, table.contains("| 97.3% accuracy |"))
        assertFalse(table, table.contains("99.1%"))
        assertTrue(table, table.contains("extracted by the model"))
    }
}
