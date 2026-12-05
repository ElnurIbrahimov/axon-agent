package me.rerere.search.vertical

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Phase 5 - the new primary sources' answers, trimmed from live responses (2026-11-06). */
class NewSourcesParsingTest {

    @Test
    fun `arxiv queries need every content word`() {
        assertEquals("all:mixture AND all:experts AND all:routing", arxivTerms("How does mixture of experts routing work?"))
        assertNull(arxivTerms("what is the"))
    }

    @Test
    fun `arxiv entries become papers with authors and abstract`() {
        val body = """<?xml version='1.0' encoding='UTF-8'?>
            <feed xmlns="http://www.w3.org/2005/Atom"><title>arXiv Query</title>
              <entry>
                <id>http://arxiv.org/abs/2410.17954v2</id>
                <title>ExpertFlow: Efficient Mixture-of-Experts Inference via
                  Predictive Expert Caching</title>
                <link href="https://arxiv.org/pdf/2410.17954v2" rel="related" type="application/pdf" title="pdf"/>
                <summary>Sparse Mixture-of-Experts (MoE) models can outperform dense models &amp; save memory.</summary>
                <published>2024-10-23T15:24:54Z</published>
                <author><name>Xin He</name></author><author><name>Shunkang Zhang</name></author>
              </entry>
            </feed>"""
        val item = parseArxiv(body).single()
        assertEquals("ExpertFlow: Efficient Mixture-of-Experts Inference via Predictive Expert Caching", item.title)
        assertEquals("https://arxiv.org/abs/2410.17954v2", item.url)
        assertEquals("2024-10-23", item.publishedDate)
        assertTrue(item.text, item.text.startsWith("arXiv - Xin He, Shunkang Zhang - Sparse Mixture-of-Experts (MoE) models can outperform dense models & save memory."))
    }

    @Test
    fun `a cut arxiv reply still gives its complete entries`() {
        val entry = """<entry><id>http://arxiv.org/abs/2410.00001v1</id><title>Whole paper</title>
            <summary>Complete.</summary><published>2024-10-01T00:00:00Z</published><author><name>A. Author</name></author></entry>"""
        val cut = """<feed xmlns="http://www.w3.org/2005/Atom">$entry<entry><id>http://arxiv.org/abs/2410.00002v1</id><title>Cut pa"""
        assertEquals(listOf("Whole paper"), parseArxiv(cut).map { it.title })
    }

    @Test
    fun `crossref records carry the venue, citations and a clean abstract`() {
        val body = """{"status":"ok","message":{"items":[
            {"DOI":"10.2139/ssrn.6555479","title":["Parameter Updater Experts"],"URL":"https://doi.org/10.2139/ssrn.6555479",
             "published":{"date-parts":[[2026,3]]},"container-title":["SSRN"],"is-referenced-by-count":4,
             "abstract":"<jats:p>We introduce parameter updater experts.</jats:p>"},
            {"DOI":"10.1/x"}]}}"""
        val item = parseCrossref(body).single()
        assertEquals("Parameter Updater Experts", item.title)
        assertEquals("SSRN - cited by 4 - We introduce parameter updater experts.", item.text)
        assertEquals("2026-03", item.publishedDate)
    }

    @Test
    fun `hugging face papers link to arxiv and models to their cards`() {
        val papers = parseHuggingFacePapers(
            """[{"paper":{"id":"2510.04694","title":"Multilingual Routing in Mixture-of-Experts","upvotes":6,
                "ai_summary":"MoE architectures exhibit language-specific routing.","publishedAt":"2025-10-06T11:09:20.000Z"}}]""",
        )
        assertEquals("https://arxiv.org/abs/2510.04694", papers.single().url)
        assertEquals("6 upvotes on Hugging Face Papers - MoE architectures exhibit language-specific routing.", papers.single().text)
        val models = parseHuggingFaceModels(
            """[{"id":"mistralai/Mixtral-8x7B-Instruct-v0.1","likes":4777,"downloads":292708,"library_name":"vllm",
                "pipeline_tag":"text-generation","createdAt":"2023-12-10T18:47:12.000Z"}]""",
        )
        assertEquals("https://huggingface.co/mistralai/Mixtral-8x7B-Instruct-v0.1", models.single().url)
        assertEquals("Hugging Face model - text-generation - 292708 downloads - 4777 likes - vllm", models.single().text)
        assertTrue(parseHuggingFaceModels("not json").isEmpty())
    }

    @Test
    fun `the ml kind is known to the planner`() {
        assertEquals(VerticalKind.ML, VerticalKind.of("ML"))
    }
}
