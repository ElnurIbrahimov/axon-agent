package me.rerere.rikkahub.ui.pages.today

import android.app.Application
import androidx.room.Room
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.belief.CheckCard
import me.rerere.rikkahub.data.ai.memory.belief.EvidenceChannel
import me.rerere.rikkahub.data.ai.memory.belief.OwnerAnswer
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoChoice
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoQuestion
import me.rerere.rikkahub.data.ai.memory.saydo.SayDoQuestions
import me.rerere.rikkahub.data.ai.memory.surprise.LastNight
import me.rerere.rikkahub.data.ai.memory.surprise.LastNightCard
import me.rerere.rikkahub.data.brief.ProactiveFeedback
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Memory plan Batch 2 - the Today memory cards: each shows at most once a day, "Fewer of these?"
 * turns one off without the others, the switches hide theirs, and his say-do pick goes to
 * SayDoQuestions.answer with his choice.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TodayMemoryCardsTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private val dayMs = 24L * 60 * 60 * 1000
    private var now = 1_763_800_000_000L // 2025-11-22 08:26 UTC

    private val question = SayDoQuestion(
        memoryId = 1,
        behaviorMemoryId = 2,
        dimension = "reply_length",
        said = "I like long, detailed answers",
        did = "You cut long replies short",
        k = 8,
        n = 10,
    )

    private class FakeSource(
        var check: CheckCard? = CheckCard(7, "Do you still work at Acme?", 1L),
        var sayDo: SayDoQuestion? = null,
        var lastNight: LastNightCard? = null,
    ) : MemoryCardSource {
        val checkAnswers = mutableListOf<Pair<CheckCard, OwnerAnswer>>()
        val sayDoAnswers = mutableListOf<Triple<SayDoQuestion, SayDoChoice, Long>>()
        var sayDoReads = 0
        var lastNightReads = 0

        override suspend fun check(nowMs: Long) = check
        override suspend fun answerCheck(card: CheckCard, answer: OwnerAnswer, nowMs: Long) {
            checkAnswers += card to answer
        }
        override suspend fun sayDo(nowMs: Long): SayDoQuestion? = sayDo.also { sayDoReads++ }
        override suspend fun answerSayDo(question: SayDoQuestion, choice: SayDoChoice, nowMs: Long) {
            sayDoAnswers += Triple(question, choice, nowMs)
        }
        override suspend fun lastNight(nowMs: Long): LastNightCard? = lastNight.also { lastNightReads++ }
    }

    private fun cards(source: MemoryCardSource) = TodayMemoryCards(context, source, clock = { now }, zone = ZoneOffset.UTC)

    @Test
    fun `an answered card stays away for the rest of the day and comes back tomorrow`() = runBlocking {
        val source = FakeSource(sayDo = question)
        val cards = cards(source)
        assertEquals(question, cards.load(sayDoOn = true, surpriseLoopOn = true).sayDo)

        cards.answerSayDo(question, SayDoChoice.SAID)
        now += 2 * 60 * 60 * 1000L
        assertNull("answered today: not again today", cards.load(sayDoOn = true, surpriseLoopOn = true).sayDo)

        now += dayMs
        assertEquals(question, cards.load(sayDoOn = true, surpriseLoopOn = true).sayDo)
    }

    @Test
    fun `his say-do pick reaches answer with his choice`() = runBlocking {
        val source = FakeSource(sayDo = question)
        val cards = cards(source)

        cards.answerSayDo(question, SayDoChoice.DEPENDS)

        assertEquals(listOf(Triple(question, SayDoChoice.DEPENDS, now)), source.sayDoAnswers)
    }

    @Test
    fun `the app source hands the say-do pick to SayDoQuestions answer`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = MemoryRepository(db.memoryDao(), database = db)
            val source = AppMemoryCardSource(repo, db.beliefDao(), SayDoQuestions(context, repo), LastNight(db.forecastDao()))

            source.answerSayDo(question, SayDoChoice.SAID, now)

            val evidence = db.beliefDao().evidenceFor(question.memoryId)
            assertTrue(
                "SAID is his word for what he said: $evidence",
                evidence.any { it.channel == EvidenceChannel.OWNER && it.polarity == 1 },
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun `a check answer reaches the source and the card is done for today`() = runBlocking {
        val source = FakeSource()
        val cards = cards(source)
        val card = cards.load(sayDoOn = true, surpriseLoopOn = true).check!!

        cards.answerCheck(card, OwnerAnswer.NOT_TRUE)

        assertEquals(listOf(card to OwnerAnswer.NOT_TRUE), source.checkAnswers)
        assertNull(cards.load(sayDoOn = true, surpriseLoopOn = true).check)
    }

    @Test
    fun `Fewer of these turns one card off and leaves the others`() = runBlocking {
        val source = FakeSource(sayDo = question)
        val cards = cards(source)

        ProactiveFeedback.decide(context, ProactiveFeedback.SAY_DO, fewer = true)
        val loaded = cards.load(sayDoOn = true, surpriseLoopOn = true)

        assertNull(loaded.sayDo)
        assertEquals("a muted card is not even read", 0, source.sayDoReads)
        assertNotNull("the other cards stay", loaded.check)
    }

    @Test
    fun `five days shown with no answer asks Fewer of these under that card`() = runBlocking {
        val source = FakeSource(sayDo = question)
        val cards = cards(source)

        repeat(ProactiveFeedback.IGNORES_BEFORE_ASKING - 1) {
            assertFalse(ProactiveFeedback.SAY_DO in cards.load(sayDoOn = true, surpriseLoopOn = true).askFewer)
            now += dayMs
        }
        val fifth = cards.load(sayDoOn = true, surpriseLoopOn = true)

        assertTrue(ProactiveFeedback.SAY_DO in fifth.askFewer)
        // An answer starts the count again.
        cards.answerSayDo(question, SayDoChoice.DID)
        now += dayMs
        assertFalse(ProactiveFeedback.SAY_DO in cards.load(sayDoOn = true, surpriseLoopOn = true).askFewer)
    }

    @Test
    fun `his switches hide their cards`() = runBlocking {
        val source = FakeSource(sayDo = question, lastNight = LastNightCard("2025-11-21", listOf("Calls Ilqar - no call logged."), 0, 4))
        val loaded = cards(source).load(sayDoOn = false, surpriseLoopOn = false)

        assertNull(loaded.sayDo)
        assertNull(loaded.lastNight)
        assertEquals(0, source.sayDoReads)
        assertEquals(0, source.lastNightReads)
        assertNotNull(loaded.check)
    }

    @Test
    fun `last night shows only with misses, and a day put away does not come back`() = runBlocking {
        val source = FakeSource(check = null, lastNight = LastNightCard("2025-11-21", emptyList(), 1, 5))
        val cards = cards(source)
        assertNull("nothing wrong: no card", cards.load(sayDoOn = true, surpriseLoopOn = true).lastNight)

        val card = LastNightCard("2025-11-21", listOf("Calls Ilqar - no call logged."), 0, 5)
        source.lastNight = card
        assertEquals(card, cards.load(sayDoOn = true, surpriseLoopOn = true).lastNight)

        cards.dismissLastNight(card)
        now += dayMs
        assertNull("the same scored day, the next morning", cards.load(sayDoOn = true, surpriseLoopOn = true).lastNight)

        source.lastNight = card.copy(day = "2025-11-22")
        assertNotNull(cards.load(sayDoOn = true, surpriseLoopOn = true).lastNight)
    }

    @Test
    fun `the weekly link shows on its day and again a week later`() = runBlocking {
        val cards = cards(FakeSource(check = null))
        assertTrue(cards.load(sayDoOn = true, surpriseLoopOn = true).knowsLink)
        now += 60 * 60 * 1000L
        assertTrue("the whole of its day", cards.load(sayDoOn = true, surpriseLoopOn = true).knowsLink)
        now += dayMs
        assertFalse(cards.load(sayDoOn = true, surpriseLoopOn = true).knowsLink)
        now += 6 * dayMs
        assertTrue(cards.load(sayDoOn = true, surpriseLoopOn = true).knowsLink)

        val day = LocalDate.parse("2026-11-22")
        assertTrue(weeklyLinkDue(null, day))
        assertFalse(weeklyLinkDue(day.minusDays(6), day))
        assertTrue(weeklyLinkDue(day.minusDays(7), day))
    }
}
