package me.rerere.rikkahub.data.ai.memory.selfmodel

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.forge.isCorrection
import me.rerere.rikkahub.data.forge.turnsOf
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Memory plan 4.1 - the owner corrects Axon in Russian and Azerbaijani too: those openings mark a
 * turn corrected, as whole words only, and every English cue reads exactly as before.
 */
class CorrectionCuesMultilingualTest {

    @Test
    fun `Russian openings mark a correction`() {
        listOf(
            "нет, другой файл",
            "Нет, не этот",
            "Не так, я просил короче",
            "неправильно",
            "Не то, что я просил",
            "опять не работает",
            "Ошибка: дата не та",
        ).forEach { assertTrue(it, isCorrection(it)) }
    }

    @Test
    fun `Azerbaijani openings mark a correction, with or without its letters`() {
        listOf(
            "yox, başqa faylı",
            "Səhv",
            "sehv, tarix başqadır",
            "Düz deyil",
            "duz deyil bu",
            "Elə yox, qısa yaz",
            "yenə alınmadı",
        ).forEach { assertTrue(it, isCorrection(it)) }
    }

    @Test
    fun `a cue must end a word`() {
        listOf(
            "yoxla bunu",
            "yoxdur problem, davam et",
            "Не только это, но и отчёт",
            "нетворкинг на завтра",
            "Yenidən yaz, amma qısa",
            "ошибками займёмся потом",
        ).forEach { assertFalse(it, isCorrection(it)) }
    }

    @Test
    fun `English cues are unchanged`() {
        listOf(
            "No, that's the wrong file", "no thanks", "nope", "Wrong one", "that's not it", "thats not it",
            "not what I asked", "didn't work", "didnt work", "doesn't work", "doesnt work", "Try again",
            "you forgot the date", "incorrect", "Stop", "undo that",
        ).forEach { assertTrue(it, isCorrection(it)) }
        listOf("thanks, now do the same for March", "nothing else", "notes please", "great").forEach {
            assertFalse(it, isCorrection(it))
        }
        assertFalse(isCorrection(null))
        assertFalse(isCorrection("   "))
    }

    @Test
    fun `a turn corrected in Russian keeps his words and the answer's model`() {
        val model = Uuid.random()
        val conversation = Conversation.ofId(
            id = Uuid.random(),
            messages = listOf(
                MessageNode.of(UIMessage.user("найди отчёт за март")),
                MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("вот он")), modelId = model)),
                MessageNode.of(UIMessage.user("не так, нужен апрель")),
                MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("готово")), modelId = model)),
            ),
        )
        val turns = turnsOf(conversation)
        assertEquals(2, turns.size)
        assertTrue(turns[0].corrected)
        assertEquals("не так, нужен апрель", turns[0].correction)
        assertEquals(model.toString(), turns[0].modelId)
        assertFalse(turns[1].corrected)
        assertNull(turns[1].correction)
    }
}
