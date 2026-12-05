package me.rerere.rikkahub.data.ai.research

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Research upgrade R2.3 / R2.5 - topic-tagged plans, English queries, specialist sources. */
class ResearchPlanTest {

    private val engine = DeepResearchEngine({ _, _, _, _ -> null }, { _, _, _ -> emptyList() }, { it })

    @Test
    fun `plans parse from tagged objects and plain strings`() {
        assertEquals(
            listOf("rag papers" to "papers", "lemon squeezy fees" to null, "kotlin cancel" to "code"),
            engine.parsePlan(
                """[{"q":"rag papers","kind":"papers"},{"q":"lemon squeezy fees","kind":"general"},
                   {"query":"kotlin cancel","kind":"CODE"}]""",
            ),
        )
        assertEquals(listOf("a" to null, "b" to null), engine.parsePlan("""Sure: ["a", "b"]"""))
        assertTrue(engine.parsePlan("no json").isEmpty())
    }

    @Test
    fun `the planner asks for English queries and topic tags`() {
        val prompt = engine.decomposePrompt("Bakıda ən yaxşı restoranlar")
        assertTrue(prompt.contains("planning web research"))
        assertTrue(prompt.contains("in English"))
        assertTrue(prompt.contains("question's own language"))
        assertTrue(prompt.contains("\"papers\""))
    }

    @Test
    fun `a tagged sub-question also asks its specialist sources`() = runBlocking {
        val asked = mutableListOf<Pair<String, String>>()
        val read = mutableListOf<String>()
        val tool = DeepResearchEngine(
            complete = { _, prompt, _, _ ->
                when {
                    prompt.contains("planning web research") ->
                        """[{"q":"rag survey","kind":"papers"},{"q":"rag in production","kind":"general"}]"""
                    prompt.contains("cited research report") -> "## Answer\nOk."
                    prompt.contains("sufficient to answer") -> "NONE"
                    else -> null
                }
            },
            search = { _, q, _ -> listOf(ResearchSource("w${q.length}abcd".take(6), "Web $q", "https://web.example/$q", "web.example")) },
            read = { s -> read += s.url; s.copy(text = "text about ${s.title}") },
            verticalSearch = { _, kind, q ->
                asked += kind to q
                listOf(ResearchSource("p1abcd", "Paper", "https://arxiv.org/abs/1", "arxiv.org"))
            },
        )
        tool.run(Settings(), "What is retrieval augmented generation?")
        assertEquals(listOf("papers" to "rag survey"), asked)
        assertTrue("the paper was read", "https://arxiv.org/abs/1" in read)
    }

    @Test
    fun `web and specialist results merge by rank`() {
        fun s(id: String, url: String) = ResearchSource(id, id, url, url.substringAfter("//").substringBefore('/'))
        val fused = fuseSources(
            listOf(s("a", "https://a.example/1"), s("b", "https://b.example/2")),
            listOf(s("c", "https://b.example/2"), s("d", "https://d.example/3")),
        )
        assertEquals(listOf("b", "a", "d"), fused.map { it.id })
    }
}
