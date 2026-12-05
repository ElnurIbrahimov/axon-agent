package me.rerere.rikkahub.data.ai.memory.saydo

import android.app.Application
import androidx.room.Room
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.ai.memory.BEHAVIOR_KIND
import me.rerere.rikkahub.data.ai.memory.belief.BeliefLedger
import me.rerere.rikkahub.data.ai.memory.belief.BeliefSource
import me.rerere.rikkahub.data.ai.memory.belief.Provenance
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Memory plan 2.2 - "Which is true?": found in his languages, once a day, and never nagging. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SayDoQuestionsTest {

    private lateinit var db: AppDatabase
    private lateinit var repo: MemoryRepository
    private lateinit var ledger: BeliefLedger
    private lateinit var questions: SayDoQuestions
    private val zone = ZoneId.systemDefault()
    private val now = LocalDateTime.of(2026, 11, 20, 12, 0).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MemoryRepository(db.memoryDao(), database = db)
        ledger = repo.beliefs!!
        questions = SayDoQuestions(RuntimeEnvironment.getApplication(), repo, zone)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun preference(text: String): Int {
        val row = repo.addMemory(MemoryRepository.GLOBAL_MEMORY_ID, text)
        repo.setKind(row.id, "preference")
        return row.id
    }

    private suspend fun habit(direction: String, k: Int, n: Int, scope: String = ChatTypes.RESEARCH): Int {
        val dimension = BehaviorDimensions.of(BehaviorDimensions.REPLY_LENGTH, scope)
        val row = repo.addMemory(
            MemoryRepository.GLOBAL_MEMORY_ID,
            "In $scope chats the user keeps the $direction reply ($k of $n, Nov).",
            provenance = Provenance(BeliefSource.DID),
        )
        repo.setKind(row.id, BEHAVIOR_KIND)
        ledger.setBehavior(row.id, dimension, k, n, BehaviorBeliefs.posterior(k, n), direction, holds = true)
        return row.id
    }

    @Test
    fun `the lexicon reads English, Russian and Azerbaijani`() {
        listOf("Prefers detailed answers", "Любит подробные ответы", "Ətraflı cavabları xoşlayır", "Likes in-depth explanations")
            .forEach { assertEquals(it, LengthPreference.LONG, lengthPreferenceOf(it)) }
        listOf("Wants short replies", "Предпочитает краткие ответы", "Qısa cavabları sevir", "Yığcam yazmağı sevir")
            .forEach { assertEquals(it, LengthPreference.SHORT, lengthPreferenceOf(it)) }
        listOf("Doesn't like short answers", "Не любит короткие ответы", "Likes green tea", "Morning briefings help him")
            .forEach { assertNull(it, lengthPreferenceOf(it)) }
    }

    @Test
    fun `a Russian preference against what he does is asked, once the habit clears the bar`() = runBlocking {
        val said = preference("Любит подробные ответы")
        val did = habit(BehaviorDimensions.SHORTER, 7, 7)
        assertNull("under 8 votes nothing is asked", questions.pending(now))

        ledger.setBehavior(did, "reply_length@research", 8, 10, BehaviorBeliefs.posterior(8, 10), BehaviorDimensions.SHORTER, holds = true)
        val question = questions.pending(now)!!
        assertEquals(said, question.memoryId)
        assertEquals(did, question.behaviorMemoryId)
        assertEquals("reply_length@research", question.dimension)
        assertEquals("Любит подробные ответы", question.said)
        assertEquals(8, question.k)
        assertEquals(10, question.n)
    }

    @Test
    fun `an Azerbaijani preference against what he does is asked`() = runBlocking {
        val said = preference("Qısa cavabları sevir")
        habit(BehaviorDimensions.SHORTER, 9, 10)
        val did = habit(BehaviorDimensions.LONGER, 9, 10, ChatTypes.CODE)

        val question = questions.pending(now)!!
        assertEquals(said, question.memoryId)
        assertEquals(did, question.behaviorMemoryId)
        assertEquals("reply_length@code", question.dimension)
    }

    @Test
    fun `one question a day`() = runBlocking {
        preference("Любит подробные ответы")
        preference("Prefers concise answers")
        habit(BehaviorDimensions.SHORTER, 8, 10)
        habit(BehaviorDimensions.LONGER, 9, 10, ChatTypes.CODE)

        val first = questions.pending(now)!!
        assertEquals("the same question all day until he answers", first, questions.pending(now + HOUR))
        questions.answer(first, SayDoChoice.DEPENDS, now + 2 * HOUR)
        assertNull("answered: nothing else today", questions.pending(now + 3 * HOUR))

        val second = questions.pending(now + DAY)!!
        assertNotEquals(first.behaviorMemoryId, second.behaviorMemoryId)
    }

    @Test
    fun `don't ask stops it for good`() = runBlocking {
        val said = preference("Prefers detailed answers")
        val did = habit(BehaviorDimensions.SHORTER, 8, 10)
        val question = questions.pending(now)!!

        questions.answer(question, SayDoChoice.DONT_ASK, now)

        assertNotNull(db.beliefDao().getBelief(said)!!.askedAt)
        assertNotNull(db.beliefDao().getBelief(did)!!.askedAt)
        assertNull(questions.pending(now + DAY))
        // Even a habit that flips the other way later is not asked about.
        preference("Wants short replies")
        habit(BehaviorDimensions.LONGER, 9, 10)
        assertNull(questions.pending(now + 40 * DAY))
    }

    @Test
    fun `an answered habit is not asked about again`() = runBlocking {
        preference("Prefers detailed answers")
        habit(BehaviorDimensions.SHORTER, 8, 10)
        questions.answer(questions.pending(now)!!, SayDoChoice.DEPENDS, now)

        assertNull(questions.pending(now + DAY))
        assertNull(questions.pending(now + 31 * DAY))
    }

    @Test
    fun `asked again only when the habit flips, and not within 30 days`() = runBlocking {
        preference("Prefers detailed answers")
        val shorterHabit = habit(BehaviorDimensions.SHORTER, 8, 10)
        questions.answer(questions.pending(now)!!, SayDoChoice.DEPENDS, now)

        // Later he says he wants short replies and starts keeping the longer ones: it flipped.
        val shortSaid = preference("Wants short replies")
        ledger.setBehavior(shorterHabit, "reply_length@research", 1, 10, BehaviorBeliefs.posterior(1, 10), BehaviorDimensions.SHORTER, holds = false)
        val longerHabit = habit(BehaviorDimensions.LONGER, 9, 10)

        assertNull("a flip within 30 days of his answer waits", questions.pending(now + 10 * DAY))
        val flipped = questions.pending(now + 32 * DAY)!!
        assertEquals(shortSaid, flipped.memoryId)
        assertEquals(longerHabit, flipped.behaviorMemoryId)
    }

    private companion object {
        const val HOUR = 60L * 60 * 1000
        const val DAY = 24 * HOUR
    }
}
