package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The answer check: the report's answer against every condition in the question. */
class ResearchAnswerCheckTest {

    private val ids = setOf("F1", "F2", "F3")

    @Test
    fun `a fenced reply parses into conditions, an alternative and searches`() {
        val raw = """
            Here is the check:
            ```json
            {"conditions":[
              {"text":"hosted the games before 1990","verdict":"met","facts":["F1","F9"]},
              {"text":"population over two million","verdict":"NOT MET","facts":["F2"]},
              {"text":"on the coast","verdict":"maybe","facts":[]}
            ],
            "alternative":"Barcelona",
            "searches":["Barcelona population 1992 census","Barcelona population 1992 census","x","third search"]}
            ```
        """.trimIndent()
        val check = parseAnswerCheck(raw, ids)!!
        assertEquals(listOf(CONDITION_MET, CONDITION_NOT_MET, CONDITION_UNKNOWN), check.conditions.map { it.verdict })
        assertEquals("unknown fact ids are dropped", listOf("F1"), check.conditions[0].facts)
        assertEquals("Barcelona", check.alternative)
        assertEquals("deduped, too-short dropped, at most two", listOf("Barcelona population 1992 census", "third search"), check.searches)
        assertEquals(1, check.met)
        assertTrue(check.needsWork)
    }

    @Test
    fun `met without a fact behind it does not count as met`() {
        val raw = """{"conditions":[{"text":"born in Vienna","verdict":"met","facts":[]}],"alternative":"none","searches":[]}"""
        val check = parseAnswerCheck(raw, ids)!!
        assertEquals(CONDITION_UNKNOWN, check.conditions.single().verdict)
        assertNull("'none' is no alternative", check.alternative)
    }

    @Test
    fun `everything met with no alternative needs no more work`() {
        val raw = """{"conditions":[{"text":"first","verdict":"met","facts":["F1"]},{"text":"second","verdict":"met","facts":["F3"]}],"alternative":"","searches":[]}"""
        val check = parseAnswerCheck(raw, ids)!!
        assertFalse(check.needsWork)
        assertEquals(2, check.met)
    }

    @Test
    fun `junk, an empty list or no reply give no check`() {
        assertNull(parseAnswerCheck(null, ids))
        assertNull(parseAnswerCheck("I could not decide.", ids))
        assertNull(parseAnswerCheck("""{"conditions":[]}""", ids))
        assertNull(parseAnswerCheck("""{"conditions":[{"verdict":"met"}]}""", ids))
    }

    @Test
    fun `the closing line says how many conditions were met and names the open ones`() {
        val all = AnswerCheck(listOf(AnswerCondition("before 1990", CONDITION_MET, listOf("F1"))), null, emptyList())
        assertEquals("\n\n_Answer checked against 1 condition of the question: 1 met._", answerCheckNote(all))

        val open = AnswerCheck(
            listOf(
                AnswerCondition("before 1990", CONDITION_MET, listOf("F1")),
                AnswerCondition("population over two million", CONDITION_UNKNOWN, emptyList()),
            ),
            null,
            emptyList(),
        )
        assertEquals(
            "\n\n_Answer checked against 2 conditions of the question: 1 met; not confirmed: population over two million._",
            answerCheckNote(open),
        )
        assertEquals(AnswerCheckStats(conditions = 2, met = 1, unresolved = listOf("population over two million")), open.stats())
    }

    @Test
    fun `the prompt carries the answer and the facts, the answer's own facts first`() {
        val sources = listOf(ResearchSource(id = "s1", title = "T", url = "https://a.example/x", domain = "a.example"))
        val facts = listOf(
            ResearchFact(id = "F1", sourceId = "s1", text = "Unrelated detail.", quote = "q"),
            ResearchFact(id = "F2", sourceId = "s1", text = "The city hosted the 1960 games.", quote = "q"),
        )
        val prompt = answerCheckPrompt("Which city ...?", "Rome hosted them [F2].", facts, sources)
        assertTrue(prompt.contains("checking a research answer"))
        assertTrue(prompt.contains("Rome hosted them [F2]."))
        assertTrue("cited facts lead", prompt.indexOf("F2 (a.example)") < prompt.indexOf("F1 (a.example)"))
        assertTrue(prompt.contains("not for pages that repeat an answer"))
    }

    @Test
    fun `the writer note names each condition's verdict and the alternative`() {
        val check = AnswerCheck(
            listOf(
                AnswerCondition("before 1990", CONDITION_MET, listOf("F1")),
                AnswerCondition("population over two million", CONDITION_NOT_MET, listOf("F2")),
            ),
            "Barcelona",
            emptyList(),
        )
        val note = answerCheckWriterNote(check)
        assertTrue(note, note.contains("before 1990: met"))
        assertTrue(note, note.contains("population over two million: not met"))
        assertTrue(note, note.contains("Barcelona"))
    }
}
