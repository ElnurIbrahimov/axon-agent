package me.rerere.rikkahub.data.ai.memory.probes

import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.rikkahub.data.db.entity.PlaceVisitEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Plan 2.3 - the day probes: a day runs 04:00 to 04:00, a longer window is judged day by day
 * (most days for habits), the language comes from the script, and a stay still going on counts.
 */
class DayProbesTest {

    private val zone = ZoneId.of("Asia/Baku")
    private val day = LocalDate.of(2026, 11, 20)

    private fun at(date: LocalDate, hour: Int, minute: Int = 0) = date.atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    private fun window(date: LocalDate) = at(date, 4) until at(date.plusDays(1), 4)

    @Test
    fun `the language of a message comes from its script`() {
        assertEquals("en", messageLanguage("Let's ship the Lighthouse draft"))
        assertEquals("ru", messageLanguage("Давай закончим черновик, ok?"))
        assertEquals("az", messageLanguage("Sabah Bakıya gedirəm"))
        assertEquals("az", messageLanguage("Şəkil göndər"))
        assertNull(messageLanguage("12:30 :)"))
    }

    @Test
    fun `a forecast window is one day and a longer window is split at 04 00`() {
        val one = probeDays(window(day), zone)
        assertEquals(listOf(day), one.map { it.date })
        assertEquals(window(day), one.single().range)
        assertEquals(at(day, 10), one.single().deadline(10, zone))
        // An hour before 4 is the next morning.
        assertEquals(at(day.plusDays(1), 2), one.single().deadline(2, zone))

        val week = probeDays(at(day, 15)..at(day.plusDays(3), 9), zone)
        assertEquals(listOf(day.plusDays(1), day.plusDays(2)), week.map { it.date })
        assertEquals(at(day.plusDays(1), 4)..(at(day.plusDays(2), 4) - 1), week[0].range)

        // No noon inside: one day, the one it starts in (04:00 to 04:00), with the whole window.
        val night = probeDays(at(day, 22)..at(day.plusDays(1), 2), zone)
        assertEquals(listOf(day), night.map { it.date })
        assertEquals(at(day, 22)..at(day.plusDays(1), 2), night.single().range)
    }

    @Test
    fun `a habit over several days holds when it held on at least half of them`() = runBlocking {
        val firstMessages = mapOf(
            day to at(day, 9),
            day.plusDays(1) to at(day.plusDays(1), 11),
            day.plusDays(2) to at(day.plusDays(2), 8, 30),
        )
        val probe = FirstChatBeforeProbe({ range ->
            firstMessages.values.filter { it in range }.map { OwnerMessage(it, "hi") }
        }, zone)
        val params = JsonObject(mapOf("hour" to JsonPrimitive(10)))
        val three = probe.check(params, at(day, 4)..at(day.plusDays(3), 3))
        assertEquals(true, three.outcome)
        assertEquals("first chat before 10:00 on 2 of 3 days", three.note)
        val oneDay = probe.check(params, window(day.plusDays(1)))
        assertEquals(false, oneDay.outcome)
        assertEquals("first chat at 11:00", oneDay.note)
    }

    @Test
    fun `a stay still going on counts as being there`() = runBlocking {
        // Home since last evening, no departure yet: the tracker's in-progress row has no end.
        val visits = mapOf(
            day.minusDays(1) to listOf(
                PlaceVisitEntity(day = day.minusDays(1).toString(), placeKey = "40.400,49.800", label = "Home", arrivedAt = at(day.minusDays(1), 20), leftAt = null, source = "fused"),
            ),
        )
        val visitsOn: suspend (LocalDate) -> List<PlaceVisitEntity> = { date -> visits[date].orEmpty() }
        val inRange = visitsIn(visitsOn, window(day), zone)
        assertEquals(1, inRange.size)
        val known = emptyMap<String, me.rerere.rikkahub.data.db.entity.KnownPlaceEntity>()
        assertEquals(true, placeMatches("home", inRange.single(), known))
        assertEquals(true, placeMatches("40.400,49.800", inRange.single(), known))
        assertEquals(false, placeMatches("Office", inRange.single(), known))
    }
}
