package me.rerere.rikkahub.data.repository

import java.time.LocalDate
import java.time.ZoneId
import me.rerere.rikkahub.data.ai.memory.foldForMatch
import me.rerere.rikkahub.data.ai.memory.queryTimeWindow
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The owner writes Azerbaijani and Russian. "İlqar" lowercased to "i" plus a combining dot and
 * split in two, "Şəbnəmin" (Şəbnəm's) and "Bakıda" (in Baku) never met "Şəbnəm" and "Bakı", and
 * the ack and time-word lists only knew English.
 */
class MultilingualRecallTest {

    private fun row(id: Int, content: String) =
        MemoryEntity(id = id, assistantId = "a", content = content, createdAt = 1, updatedAt = id.toLong())

    @Test
    fun `the dotted capital I and Azerbaijani letters fold for matching`() {
        assertEquals("ilqar", foldForMatch("İlqar"))
        assertEquals("sebnem", foldForMatch("Şəbnəm"))
        assertEquals("baki", foldForMatch("Bakı"))
        assertEquals("кирилл", foldForMatch("Кирилл"))
        // "İlqar" used to tokenize as "lqar" (the "i" alone is too short to keep).
        assertEquals(listOf("ilqar"), memoryQueryTokens("İlqar"))
    }

    @Test
    fun `an İ-name is found by its typed spelling, by words and by the name graph`() {
        assertTrue(entityNameMatchesQuery("İlqar", memoryQueryTokens("ilqar nə vaxt gəlir").toSet()))
        assertTrue(entityNameMatchesQuery("Ilqar", memoryQueryTokens("İlqar haqqında").toSet()))
        val rows = listOf(row(1, "User's friend İlqar works at a logistics firm"), row(2, "User likes tea"))
        assertEquals(listOf(1), rankMemoryEntitiesLexical(rows, "ilqar harada işləyir", 10).map { it.id })
    }

    @Test
    fun `a case ending still matches the name or place it is on`() {
        assertTrue(entityNameMatchesQuery("Şəbnəm", memoryQueryTokens("Şəbnəmin ad günü nə vaxtdır").toSet()))
        val rows = listOf(
            row(1, "User lives in Bakı"),
            row(2, "User's sister Şəbnəm is a doctor"),
            row(3, "User likes tea"),
        )
        assertEquals(listOf(1), rankMemoryEntitiesLexical(rows, "Bakıda hava necədir", 10).map { it.id })
        assertEquals(listOf(2), rankMemoryEntitiesLexical(rows, "Şəbnəmə nə hədiyyə alım", 10).map { it.id })
        assertEquals(listOf(1), rankMemoryEntitiesLexical(rows, "where do I live", 10).map { it.id })
        // Endings are letters on a stem of four or more: numbers and short words stay exact.
        assertFalse(tokenMatchesWord("1234", "12345"))
        assertFalse(tokenMatchesWord("tea", "team"))
    }

    @Test
    fun `Azerbaijani and Russian acks skip recall, real questions do not`() {
        for (text in listOf("sağ ol", "Təşəkkürlər!", "oldu", "yaxşı", "hə", "спасибо", "ок, понял", "спасибо большое")) {
            assertTrue("expected trivial: $text", isTrivialRecallQuery(text))
        }
        for (text in listOf("Şəbnəm", "Bakıda hava necədir", "İlqar haqqında", "где живёт Кирилл")) {
            assertFalse("expected recall: $text", isTrivialRecallQuery(text))
        }
    }

    @Test
    fun `Azerbaijani and Russian time words open a window`() {
        val zone = ZoneId.of("UTC")
        val today = LocalDate.of(2026, 11, 6) // a Friday
        fun day(date: LocalDate) = date.atStartOfDay(zone).toInstant().toEpochMilli()
        val yesterday = day(today.minusDays(1)) until day(today)
        assertEquals(yesterday, queryTimeWindow("dünən nə etdim", today, zone))
        assertEquals(yesterday, queryTimeWindow("что я делал вчера", today, zone))
        val lastWeek = day(LocalDate.of(2026, 10, 26)) until day(LocalDate.of(2026, 11, 2))
        assertEquals(lastWeek, queryTimeWindow("keçən həftə kimlə görüşdüm", today, zone))
        assertEquals(lastWeek, queryTimeWindow("что было на прошлой неделе", today, zone))
        val threeDaysAgo = day(today.minusDays(3)) until day(today.minusDays(2))
        assertEquals(threeDaysAgo, queryTimeWindow("3 gün əvvəl", today, zone))
        assertEquals(threeDaysAgo, queryTimeWindow("3 дня назад", today, zone))
        val march = day(LocalDate.of(2026, 3, 1)) until day(LocalDate.of(2026, 4, 1))
        assertEquals(march, queryTimeWindow("martda nə oldu", today, zone))
        assertEquals(march, queryTimeWindow("что было в марте", today, zone))
        assertEquals(day(LocalDate.of(2026, 5, 1)) until day(today.plusDays(1)), queryTimeWindow("с мая", today, zone))
        assertNull(queryTimeWindow("Bakıda hava necədir", today, zone))
    }
}
