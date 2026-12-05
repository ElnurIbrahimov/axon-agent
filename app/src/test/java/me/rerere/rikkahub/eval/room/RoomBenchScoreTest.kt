package me.rerere.rikkahub.eval.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The room bench's scoring runs in the gate; the bench itself (RoomBenchEval) is opt-in. */
class RoomBenchScoreTest {

    @Test
    fun `the judge reads every reply against the ones before it`() {
        val prompt = RoomBenchScore.judgePrompt("Gabala or Quba?", listOf("Juno" to "Gabala.", "Rex" to "Quba\nis cheaper."))
        assertTrue(prompt, prompt.contains("[1] Juno: Gabala.\n[2] Rex: Quba is cheaper.\n"))
        assertTrue(prompt.contains("only against the replies BEFORE it"))
    }

    @Test
    fun `a fenced answer is read, and the first reply never repeats or disagrees`() {
        val raw = """
            Here you go:
            ```json
            {"replies":[{"new":2,"repeat":true,"disagree":true},{"new":"1","repeat":"true","disagree":false}],"useful":8}
            ```
        """.trimIndent()
        val verdict = RoomBenchScore.parse(raw, count = 2)!!
        assertEquals(ReplyVerdict(newIdeas = 2, repeats = false, disagrees = false), verdict.replies[0])
        assertEquals(ReplyVerdict(newIdeas = 1, repeats = true, disagrees = false), verdict.replies[1])
        assertEquals(8, verdict.useful)
    }

    @Test
    fun `an answer that skips a reply or is not JSON counts as unjudged`() {
        assertNull(RoomBenchScore.parse("""{"replies":[{"new":1}],"useful":5}""", count = 2))
        assertNull(RoomBenchScore.parse("no idea", count = 1))
        assertNull(RoomBenchScore.parse("{broken", count = 1))
        assertNull("a useful score outside 1-10 is dropped", RoomBenchScore.parse("""{"replies":[{"new":1}],"useful":42}""", 1)!!.useful)
    }

    @Test
    fun `the scores count repeats and disagreements among the later replies only`() {
        val rounds = listOf(
            RoundRecord(
                question = "a",
                replies = listOf("Juno" to "x", "Rex" to "y", "Sage" to "z"),
                firstWordMs = 1_200,
                usd = 0.002,
                verdict = RoundVerdict(
                    listOf(ReplyVerdict(2, false, false), ReplyVerdict(0, true, false), ReplyVerdict(1, false, true)),
                    useful = 6,
                ),
            ),
            RoundRecord(
                question = "b",
                replies = listOf("Juno" to "x", "Rex" to "y"),
                passed = 1,
                folded = 1,
                firstWordMs = 800,
                usd = null,
                verdict = RoundVerdict(listOf(ReplyVerdict(1, false, false), ReplyVerdict(1, false, false)), useful = 8),
            ),
            RoundRecord(question = "c", replies = emptyList(), failed = 3),
        )
        val score = RoomBenchScore.score(rounds)
        assertEquals(1.0 / 3, score.repeatRate, 1e-9)
        assertEquals(1.0 / 3, score.disagreementRate, 1e-9)
        assertEquals("5 ideas over 5 judged replies", 1.0, score.ideasPerReply, 1e-9)
        assertEquals(1_000L, score.medianFirstWordMs)
        assertEquals("only priced rounds are averaged", 0.002, score.usdPerQuestion!!, 1e-12)
        assertEquals(7.0, score.useful, 1e-9)
        assertEquals(listOf(3, 2, 5, 1, 1, 3), listOf(score.rounds, score.judged, score.replies, score.passed, score.folded, score.failed))
    }

    @Test
    fun `one agent has no later replies, so its repeat rate is not a number`() {
        val one = RoomBenchScore.score(
            listOf(RoundRecord("a", listOf("Juno" to "x"), verdict = RoundVerdict(listOf(ReplyVerdict(3, false, false)), useful = 7))),
        )
        assertTrue(one.repeatRate.isNaN())
        val table = RoomBenchScore.table(listOf("one agent" to one))
        assertTrue(table, table.contains("| one agent | 1 (1) | 1 | n/a | 3.00 | n/a | n/a | n/a | 7.00 | 0 / 0 / 0 / 0 |"))
    }

    @Test
    fun `a model's family ignores its vendor and version`() {
        assertEquals("claude", RoomBenchScore.familyOf("anthropic/claude-sonnet-4.5"))
        assertEquals("deepseek", RoomBenchScore.familyOf("deepseek-chat"))
        assertEquals("gpt", RoomBenchScore.familyOf("openai/gpt-5-mini"))
        assertEquals("glm", RoomBenchScore.familyOf("glm-4.6"))
    }
}
