package me.rerere.rikkahub.data.ai.research

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Russian and Azerbaijani runs: sentences, "latest" words and a search in the question's language. */
class ResearchLocalLanguageTest {

    @Test
    fun `a Russian paragraph is checked sentence by sentence`() {
        val claims = draftClaims("Цена упала до 152 долларов [F1]. Спрос вырос на 10% [F2].")
        assertEquals(listOf(listOf("F1"), listOf("F2")), claims.map { it.factIds })
    }

    @Test
    fun `Azerbaijani sentences starting with Ə or İ are split too`() {
        val claims = draftClaims("Qiymət 152 dollara düşdü [F1]. Əhali artdı [F2]. İxrac azaldı [F3].")
        assertEquals(listOf(listOf("F1"), listOf("F2"), listOf("F3")), claims.map { it.factIds })
    }

    @Test
    fun `a finished Russian report reads as one claim per sentence`() {
        val claims = reportClaims("## Answer\nЦена упала до 152 долларов [citation,a.example](s1). Спрос вырос [citation,b.example](s2).")
        assertEquals(listOf(listOf("s1"), listOf("s2")), claims.map { it.sourceIds })
    }

    @Test
    fun `Azerbaijani latest and this-week questions get a window`() {
        assertEquals("day", inferRecency("Bu gün neft qiyməti nə qədərdir?"))
        assertEquals("day", inferRecency("Dünən Bakıda nə baş verdi?"))
        assertEquals("week", inferRecency("Bu həftə Bakıda nə baş verdi?"))
        assertEquals("week", inferRecency("Ən son xəbərlər"))
        assertEquals("month", inferRecency("Bu ay valyuta məzənnəsi"))
        assertEquals("year", inferRecency("Bu İl neçə turist gəldi?"))
    }

    @Test
    fun `Azerbaijani words that only look like a window get none`() {
        assertNull(inferRecency("Bu günəş paneli necə işləyir?"))
        assertNull(inferRecency("Bu günə qədər neçə ölkə Azərbaycanı tanıyıb?"))
        assertNull(inferRecency("Bu ayaqqabı nə qədərdir?"))
        assertNull(inferRecency("Ən sonda nə oldu?"))
    }

    @Test
    fun `a Russian or Azerbaijani question also searches in its own language`() {
        val english = listOf("Baku metro new stations 2026" to null, "Baku metro expansion plan" to "general")
        val az = "Bakı metrosunun yeni stansiyaları nə vaxt açılacaq?"
        assertEquals(english + (az to null), withNativeSearch(english, az))
        val ru = "Когда откроют новые станции бакинского метро?"
        assertEquals(english + (ru to null), withNativeSearch(english, ru))
        // Nothing to add when the planner already searched in that language, or the question is English.
        val withAz = english + ("Bakı metrosu yeni stansiyalar" to null)
        assertEquals(withAz, withNativeSearch(withAz, az))
        assertEquals(english, withNativeSearch(english, "When will the new Baku metro stations open?"))
    }

    @Test
    fun `a capital dotted I still meets its lowercase form`() {
        assertTrue(researchTokens("İlham Əliyev").contains("ilham"))
    }
}
