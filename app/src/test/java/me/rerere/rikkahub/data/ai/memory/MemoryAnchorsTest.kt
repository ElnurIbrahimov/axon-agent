package me.rerere.rikkahub.data.ai.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Plan 1.3 - what two memories must agree on before they may merge: dates, numbers, names and
 * negation, in English, Russian and Azerbaijani.
 */
class MemoryAnchorsTest {

    private fun dates(text: String) = memoryAnchorsOf(text).dates

    private fun conflict(a: String, b: String, knownNames: List<String> = emptyList()) =
        anchorsConflict(memoryAnchorsOf(a, knownNames), memoryAnchorsOf(b, knownNames))

    @Test
    fun `the same day reads the same in every language and format`() {
        listOf(
            "Dentist appointment March 3",
            "Dentist on the 3rd of March",
            "Mar. 3rd: dentist",
            "Стоматолог 3 марта",
            "Стоматолог 3-го марта",
            "Stomatoloq 3 mart",
            "Stomatoloq 3 martda",
            "Həkim martın 3-ü",
            "Dentist 2026-03-03",
            "Dentist 03.03",
            "Dentist 03.03.2026",
            "Dentist 03/03",
        ).forEach { assertEquals(it, setOf("3-3"), dates(it)) }
        assertEquals(setOf("5-3"), dates("Встреча 3 мая"))
        assertEquals(setOf("5-3"), dates("Görüş 3 mayda"))
        assertEquals(setOf("12-15"), dates("Görüş 15 dekabr"))
        assertEquals(setOf("1-9"), dates("Flight on 9 January"))
    }

    @Test
    fun `English may before a verb is not a month, 3 may alone still is`() {
        assertEquals(emptySet<String>(), dates("Option 3 may fail under load"))
        assertEquals(emptySet<String>(), dates("Build 2 may not start"))
        assertEquals(setOf("5-3"), dates("Görüş 3 may"))
        assertEquals(setOf("5-3"), dates("Trip on 3 May 2026"))
    }

    @Test
    fun `a different day is a conflict, a different format of the same day is not`() {
        assertTrue(conflict("Dentist appointment March 3", "Dentist appointment March 5"))
        assertTrue(conflict("Стоматолог 3 марта", "Стоматолог 5 марта"))
        assertTrue(conflict("Stomatoloq 3 mart", "Stomatoloq 5 mart"))
        assertTrue(conflict("Dentist 2026-03-03", "Dentist 2026-03-05"))
        // The year stays a number, so another year still differs.
        assertTrue(conflict("Trip on 2026-03-03", "Trip on 2027-03-03"))
        assertFalse(conflict("Dentist appointment March 3", "Dentist appointment on 2026-03-03"))
        assertFalse(conflict("Dentist appointment March 3", "Стоматолог 3 марта"))
    }

    @Test
    fun `every number counts, short ones and versions included`() {
        assertEquals(setOf("0.78"), memoryAnchorsOf("Orchard v0.78").numbers)
        assertTrue(memoryAnchorsOf("Orchard v0.78").dates.isEmpty())
        assertTrue(conflict("Orchard v0.78 is the best run", "Orchard v0.80 is the best run"))
        assertTrue(conflict("Gym class at 7 on Mondays", "Gym class at 8 on Mondays"))
        assertTrue(conflict("Weighs 12.05 kg", "Weighs 12.50 kg"))
        // A decimal is not a date.
        assertTrue(memoryAnchorsOf("Takes 1.5 pills").dates.isEmpty())
        assertEquals(setOf("1.5"), memoryAnchorsOf("Выпивает 1,5 литра воды").numbers)
    }

    @Test
    fun `negation in English, Russian and Azerbaijani`() {
        listOf(
            "User does not like tea",
            "User doesn't eat meat",
            "User never flies",
            "User no longer smokes",
            "Пользователь не пьёт кофе",
            "Кофе нет",
            "Никогда не летает",
            "Bu doğru deyil",
            "Onun maşını yoxdur",
            "Heç vaxt uçmur",
        ).forEach { assertTrue(it, memoryAnchorsOf(it).negated) }
        listOf("User likes tea", "User uses Notion daily", "Небо голубое", "Nəticə yaxşıdır").forEach {
            assertFalse(it, memoryAnchorsOf(it).negated)
        }
        assertTrue(conflict("User likes tea", "User does not like tea"))
        assertFalse(conflict("User doesn't drink coffee", "User does not drink coffee"))
    }

    @Test
    fun `names are capitalised words inside a sentence, plus the known ones`() {
        assertEquals(setOf("nigar", "baku"), memoryAnchorsOf("User's sister Nigar lives in Baku").names)
        assertEquals(setOf("sebnem", "baki"), memoryAnchorsOf("Our friend Şəbnəm lives in Bakı").names)
        // A word that opens the sentence is capitalised anyway; a known entity name still counts.
        assertTrue(memoryAnchorsOf("Sarah teaches maths").names.isEmpty())
        assertEquals(setOf("sarah"), memoryAnchorsOf("Sarah teaches maths", listOf("Sarah")).names)
        assertTrue(conflict("User's sister Nigar lives in Baku", "User's sister Leyla lives in Baku"))
        assertFalse(conflict("User's sister Nigar lives in Baku", "User's sister Nigar lives in Baku now"))
    }

    @Test
    fun `an extension is not a conflict, but the shorter text does not cover it`() {
        assertFalse(conflict("Dentist appointment", "Dentist appointment March 3"))
        assertFalse(conflict("Gym class on Mondays", "Gym class on Mondays at 7"))
        assertFalse(conflict("User has a dog", "User has a dog named Rex"))
        val bare = memoryAnchorsOf("Dentist appointment")
        val dated = memoryAnchorsOf("Dentist appointment March 3")
        assertTrue(anchorsCover(kept = dated, dropped = bare))
        assertFalse(anchorsCover(kept = bare, dropped = dated))
    }
}
