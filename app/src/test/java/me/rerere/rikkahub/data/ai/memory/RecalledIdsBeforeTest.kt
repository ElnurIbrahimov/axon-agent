package me.rerere.rikkahub.data.ai.memory

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.entity.MemoryBeliefEntity
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Plan 1.5 - a correction of a memory the previous reply used became a duplicate when that memory
 * ranked outside the nearest offers. The reply's recalled ids (and rows a recent contradiction
 * left labile) are now always offered, so the extractor can update them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RecalledIdsBeforeTest {

    private fun conversation(vararg messages: UIMessage): Conversation =
        Conversation(assistantId = kotlin.uuid.Uuid.random(), messageNodes = messages.map { it.toMessageNode() })

    private fun user(text: String) = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text(text)))

    private fun reply(text: String, vararg ids: Int) = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(UIMessagePart.Text(text)),
        annotations = if (ids.isEmpty()) emptyList() else listOf(UIMessageAnnotation.RecalledMemory(ids = ids.toList(), count = ids.size)),
    )

    @Test
    fun `the ids come from the reply just before his latest message`() {
        val chat = conversation(
            user("Where do I live?"),
            reply("In Baku.", 3, 4),
            user("No, Berlin now"),
            reply("Noted.", 9),
        )
        assertEquals(listOf(3, 4), recalledIdsBefore(chat))
    }

    @Test
    fun `an older reply's recall does not count`() {
        val chat = conversation(
            user("Where do I live?"),
            reply("In Baku.", 3),
            user("And my job?"),
            reply("You did not say."),
            user("I teach now"),
        )
        assertEquals(emptyList<Int>(), recalledIdsBefore(chat))
    }

    @Test
    fun `a first message has no reply before it`() {
        assertEquals(emptyList<Int>(), recalledIdsBefore(conversation(user("Hi"), reply("Hello", 1))))
        assertEquals(emptyList<Int>(), recalledIdsBefore(conversation()))
    }

    @Test
    fun `forced offers add up to three recalled rows and mark labile ones`() {
        val nearest = listOf(AssistantMemory(id = 1, content = "User likes tea"))
        val recalled = listOf(AssistantMemory(id = 1, content = "User likes tea")) +
            (2..6).map { AssistantMemory(id = it, content = "Recalled fact number $it") }
        val labile = listOf(AssistantMemory(id = 7, content = "User lives in Baku"))

        val offers = composeExtractionOffers(nearest, recalled, labile, labileIds = setOf(1, 7))

        assertEquals(listOf(1, 2, 3, 4, 7), offers.map { it.first })
        assertTrue(offers.first { it.first == 7 }.second.startsWith(RECENTLY_CONTRADICTED_LABEL))
        assertTrue(offers.first { it.first == 1 }.second.startsWith(RECENTLY_CONTRADICTED_LABEL))
        assertFalse(offers.first { it.first == 2 }.second.startsWith(RECENTLY_CONTRADICTED_LABEL))
        // A labelled offer may still be updated, and the prompt says what the label means.
        assertTrue(7 in updatableOfferIds(offers))
        assertTrue(buildMemoryExtractionPrompt("User: no, Berlin", offers).contains("were found wrong lately"))
    }

    @Test
    fun `a label the model copied never reaches the stored text`() {
        val op = parseExtractionOps(
            """{"ops":[{"op":"update","id":7,"content":"(recently contradicted) (slot: owner.home_city) User lives in Berlin","reason":"conflict"}]}""",
        ).single() as MemoryOp.Update
        assertEquals("User lives in Berlin", op.content)
    }

    @Test
    fun `a 390-character memory with a slot reaches the prompt whole`() {
        val text = "User " + "x".repeat(380) + " end."
        val offer = extractionOffer(5, text, tags = "slot:owner.home_city")
        assertTrue(buildMemoryExtractionPrompt("User: hi", listOf(offer)).contains(" end."))
    }

    @Test
    fun `only rows of the pool are offered, and labile rows are found`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val repo = MemoryRepository(db.memoryDao(), database = db)
            val mine = repo.addMemory("a1", "User lives in Baku").id
            val other = repo.addMemory("a2", "User likes jazz").id
            val calm = repo.addMemory("a1", "User drinks tea").id
            assertEquals(listOf(mine), repo.rowsInScope("a1", listOf(other, mine)).map { it.id })

            val now = System.currentTimeMillis()
            db.beliefDao().upsertBelief(
                MemoryBeliefEntity(memoryId = mine, sourceType = "said", conf0 = 0.85, confidence = 0.6, labileUntil = now + 60_000, createdAt = now, updatedAt = now),
            )
            db.beliefDao().upsertBelief(
                MemoryBeliefEntity(memoryId = other, sourceType = "said", conf0 = 0.85, confidence = 0.6, labileUntil = now + 60_000, createdAt = now, updatedAt = now),
            )
            db.beliefDao().upsertBelief(
                MemoryBeliefEntity(memoryId = calm, sourceType = "said", conf0 = 0.85, confidence = 0.85, labileUntil = now - 1, createdAt = now, updatedAt = now),
            )
            assertEquals(listOf(mine), repo.labileMemoryIds("a1", now))
        } finally {
            db.close()
        }
    }
}
