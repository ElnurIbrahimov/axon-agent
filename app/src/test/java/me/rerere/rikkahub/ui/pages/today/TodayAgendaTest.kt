package me.rerere.rikkahub.ui.pages.today

import android.Manifest
import android.app.Application
import android.provider.CalendarContract
import me.rerere.rikkahub.testsupport.FakeCalendarProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * T4: Today shows today's agenda from the phone's calendar (a local query, no model call) and the
 * brief's weather line when the brief has a city.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TodayAgendaTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val zone = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 12, 3)
    private fun at(hour: Int, minute: Int = 0, day: LocalDate = today) = day.atTime(hour, minute).toInstant(zone).toEpochMilli()
    private val now = at(7)

    private fun calendar(): FakeCalendarProvider =
        Robolectric.setupContentProvider(FakeCalendarProvider::class.java, CalendarContract.AUTHORITY).apply {
            addCalendar(1, "Personal", primary = true)
        }

    @Test
    fun todaysEventsInOrder() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR)
        val cal = calendar()
        cal.addEvent(1, "Standup", at(10), at(10, 15))
        cal.addEvent(1, "Dentist", at(16), at(17), location = "Nizami st.")
        cal.addEvent(1, "Breakfast with Ilqar", at(8, 30), at(9, 30))
        cal.addEvent(1, "Rashad's birthday", at(0), at(0, day = today.plusDays(1)), allDay = true)
        cal.addEvent(1, "Tomorrow's flight", at(9, day = today.plusDays(1)), at(12, day = today.plusDays(1)))
        cal.addEvent(1, "Yesterday's call", at(15, day = today.minusDays(1)), at(16, day = today.minusDays(1)))

        val agenda = todayAgenda(app, zone, now)!!
        assertEquals(listOf("Rashad's birthday", "Breakfast with Ilqar", "Standup", "Dentist"), agenda.map { it.title })
        assertEquals(true, agenda.first().allDay)
        assertEquals("Nizami st.", agenda.last().location)
    }

    @Test
    fun noCalendarPermissionMeansNoCard() {
        calendar().addEvent(1, "Standup", at(10), at(10, 15))
        shadowOf(app).denyPermissions(Manifest.permission.READ_CALENDAR)
        assertNull(todayAgenda(app, zone, now))
    }

    @Test
    fun allDayEventsBelongToTheirUtcDayInBaku() {
        // Fix round 1, I4: all-day rows sit at UTC midnight. His day in Baku (UTC+4) runs 20:00 UTC
        // yesterday to 20:00 UTC today, so yesterday's all-day event used to show as today's.
        shadowOf(app).grantPermissions(Manifest.permission.READ_CALENDAR)
        val baku = java.time.ZoneId.of("Asia/Baku")
        fun utcMidnight(day: LocalDate) = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        fun local(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(baku).toInstant().toEpochMilli()
        val yesterday = today.minusDays(1)
        val cal = calendar()
        cal.addEvent(1, "New Year's Eve", utcMidnight(yesterday), utcMidnight(today), allDay = true)
        cal.addEvent(1, "Rashad's birthday", utcMidnight(today), utcMidnight(today.plusDays(1)), allDay = true)
        cal.addEvent(1, "Late call", local(yesterday, 23), local(today, 0))
        cal.addEvent(1, "Standup", local(today, 10), local(today, 11))
        cal.addEvent(1, "Tomorrow's trip", utcMidnight(today.plusDays(1)), utcMidnight(today.plusDays(2)), allDay = true)
        val agenda = todayAgenda(app, baku, local(today, 7))!!
        assertEquals(listOf("Rashad's birthday", "Standup"), agenda.map { it.title })
    }

    @Test
    fun theWeatherLineUsesTheBriefsCity() {
        val prompt = me.rerere.rikkahub.data.brief.DailyBriefJob.prompt("Baku")
        assertEquals("Baku", briefCity(prompt))
        assertNull("no city set: the brief looks it up itself, Today shows no weather", briefCity(me.rerere.rikkahub.data.brief.DailyBriefJob.prompt(null)))
        assertNull(briefCity(null))

        val geocode = """{"results":[{"name":"Baku","country":"Azerbaijan","latitude":40.4,"longitude":49.9}]}"""
        val forecast = """{"current":{"temperature_2m":12.4,"weather_code":2},"daily":{"time":["2026-12-03"],"weather_code":[3],"temperature_2m_max":[14.2],"temperature_2m_min":[7.6],"precipitation_probability_max":[20]}}"""
        assertEquals("Baku: 12°, Partly cloudy · 8°–14°", todayWeatherLine(geocode, forecast))
        assertNull("a payload without the fields gives no line", todayWeatherLine("{}", forecast))
    }

    @Test
    fun aFailedWeatherLookupIsNotRepeatedForTenMinutes() {
        // Fix round 1, m5: offline, every Today resume repeated the lookup, each up to 15 s.
        val client = okhttp3.OkHttpClient()
        var lookups = 0
        val failing: (okhttp3.OkHttpClient, String) -> String? = { _, _ -> lookups++; null }
        val city = "Nowhere-${System.nanoTime()}"
        val t0 = 1_800_000_000_000L
        assertNull(TodayWeather.line(client, city, t0, failing))
        assertNull(TodayWeather.line(client, city, t0 + 5 * 60_000L, failing))
        assertEquals("the failure is remembered for ten minutes", 1, lookups)
        assertNull(TodayWeather.line(client, city, t0 + 11 * 60_000L, failing))
        assertEquals("then it is tried again", 2, lookups)
    }
}
