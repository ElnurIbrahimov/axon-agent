package me.rerere.rikkahub.ui.pages.today

import android.content.Context
import android.provider.CalendarContract
import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.time.ZoneId
import kotlin.math.roundToInt

private const val TAG = "TodayAgenda"

/** T4 - one event on Today's agenda. */
internal data class AgendaEvent(
    val id: Long,
    val title: String,
    val beginMs: Long,
    val endMs: Long,
    val allDay: Boolean,
    val location: String,
)

/** At most this many events on the card; the rest are a tap away in his calendar app. */
internal const val AGENDA_MAX = 8

/**
 * Today's events from the phone's calendar, all-day ones first, then by start: a local query, no
 * model call. Null without the calendar permission (no card at all); empty when the day is free.
 *
 * All-day rows sit at UTC midnight, so they are asked for with today's date as a UTC day and kept
 * when their UTC dates cover today; timed rows are asked for with his local day and kept when they
 * overlap it (the provider's bounds are inclusive: a call that ended at midnight is yesterday's).
 */
internal fun todayAgenda(
    context: Context,
    zone: ZoneId = ZoneId.systemDefault(),
    nowMs: Long = System.currentTimeMillis(),
    max: Int = AGENDA_MAX,
): List<AgendaEvent>? {
    if (!me.rerere.rikkahub.data.ai.tools.local.hasCalendarReadPermission(context)) return null
    val day = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
    val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val utcStart = day.atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
    val utcEnd = day.plusDays(1).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
    val timed = instances(context, start, end)?.filter { !it.allDay && it.beginMs < end && it.endMs > start } ?: return null
    val allDay = instances(context, utcStart, utcEnd)?.filter { it.allDay && coversUtcDay(it, day) } ?: return null
    return agendaInOrder(allDay + timed).take(max)
}

/** An all-day row covers [day] when its UTC dates do: first day <= day < the day after its last. */
private fun coversUtcDay(event: AgendaEvent, day: java.time.LocalDate): Boolean {
    val first = Instant.ofEpochMilli(event.beginMs).atZone(java.time.ZoneOffset.UTC).toLocalDate()
    val after = Instant.ofEpochMilli(event.endMs).atZone(java.time.ZoneOffset.UTC).toLocalDate().let { if (it <= first) first.plusDays(1) else it }
    return !day.isBefore(first) && day.isBefore(after)
}

/** The calendar's instances between [from] and [to] (the provider's own window); null when refused. */
private fun instances(context: Context, from: Long, to: Long): List<AgendaEvent>? {
    val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
        .appendPath(from.toString())
        .appendPath(to.toString())
        .build()
    val projection = arrayOf(
        CalendarContract.Instances.EVENT_ID,
        CalendarContract.Instances.TITLE,
        CalendarContract.Instances.BEGIN,
        CalendarContract.Instances.END,
        CalendarContract.Instances.ALL_DAY,
        CalendarContract.Instances.EVENT_LOCATION,
    )
    val events = mutableListOf<AgendaEvent>()
    try {
        context.contentResolver.query(uri, projection, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { cursor ->
            while (cursor.moveToNext()) {
                events += AgendaEvent(
                    id = cursor.getLong(0),
                    title = cursor.getString(1).orEmpty(),
                    beginMs = cursor.getLong(2),
                    endMs = cursor.getLong(3),
                    allDay = cursor.getInt(4) == 1,
                    location = cursor.getString(5).orEmpty(),
                )
            }
        }
    } catch (e: SecurityException) {
        Log.w(TAG, "calendar read refused", e)
        return null
    }
    return events
}

/** All-day events first, then by start, then by title. */
internal fun agendaInOrder(events: List<AgendaEvent>): List<AgendaEvent> =
    events.sortedWith(compareByDescending<AgendaEvent> { it.allDay }.thenBy { it.beginMs }.thenBy { it.title })

/**
 * The city the daily brief reads the weather for: its prompt says `get_weather with
 * location="X"` when he set one. Null when there is no brief or no city.
 */
internal fun briefCity(prompt: String?): String? =
    Regex("get_weather with location=\"([^\"]+)\"").find(prompt.orEmpty())?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

/**
 * The brief's weather line for Today from the two Open-Meteo answers get_weather reads:
 * "Baku: 12°, Partly cloudy · 8°–14°". Null when a field is missing.
 */
internal fun todayWeatherLine(geocodeJson: String, forecastJson: String): String? {
    val envelope = me.rerere.rikkahub.data.ai.tools.local.weatherEnvelope(geocodeJson, forecastJson, days = 1) ?: return null
    val root = runCatching { Json.parseToJsonElement(envelope).jsonObject }
        .onFailure { Log.w(TAG, "weather envelope unreadable", it) }
        .getOrNull() ?: return null
    val place = root["location"]?.jsonPrimitive?.contentOrNull?.substringBefore(',')?.trim() ?: return null
    val current = root["current"]?.jsonObject
    val temperature = current?.get("temperature_c")?.jsonPrimitive?.doubleOrNull?.roundToInt() ?: return null
    val condition = current["condition"]?.jsonPrimitive?.contentOrNull ?: return null
    val today = root["daily"]?.jsonArray?.firstOrNull()?.jsonObject
    val low = today?.get("min_c")?.jsonPrimitive?.doubleOrNull?.roundToInt()
    val high = today?.get("max_c")?.jsonPrimitive?.doubleOrNull?.roundToInt()
    val range = if (low != null && high != null) " · $low°–$high°" else ""
    return "$place: $temperature°, $condition$range"
}

/**
 * The weather line for [city], fetched from Open-Meteo (keyless, as get_weather) at most once an
 * hour per city; null when the lookup fails, and a failure is not tried again for ten minutes
 * (offline, each try could take 15 s on every Today resume). Runs off the main thread.
 */
internal object TodayWeather {
    private const val FRESH_MS = 60 * 60 * 1000L
    private const val FAILED_FRESH_MS = 10 * 60 * 1000L

    /** The last answer for a city: its line (null after a failure) and when it came. */
    private data class Cached(val city: String, val line: String?, val atMs: Long)

    @Volatile
    private var cached: Cached? = null

    fun line(
        client: okhttp3.OkHttpClient,
        city: String,
        nowMs: Long = System.currentTimeMillis(),
        fetch: (okhttp3.OkHttpClient, String) -> String? = ::fetchLine,
    ): String? {
        cached?.let { c ->
            val fresh = if (c.line != null) FRESH_MS else FAILED_FRESH_MS
            if (c.city == city && nowMs - c.atMs < fresh) return c.line
        }
        val fetched = fetch(client, city)
        cached = Cached(city, fetched, nowMs)
        return fetched
    }

    /** Open-Meteo's geocode and forecast for [city], as the one weather line; null when either fails. */
    private fun fetchLine(client: okhttp3.OkHttpClient, city: String): String? = try {
        val http = client.newBuilder().callTimeout(15, java.util.concurrent.TimeUnit.SECONDS).build()
        fun get(url: String): String? = http.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { response ->
            if (response.isSuccessful) response.body?.string()?.take(200_000) else null
        }
        get(me.rerere.rikkahub.data.ai.tools.local.buildGeocodeUrl(city))?.let { geocode ->
            me.rerere.rikkahub.data.ai.tools.local.geocodeCoords(geocode)?.let { point ->
                get(me.rerere.rikkahub.data.ai.tools.local.buildForecastUrl(point.latitude, point.longitude, 1))
                    ?.let { forecast -> todayWeatherLine(geocode, forecast) }
            }
        }
    } catch (e: java.io.IOException) {
        Log.w(TAG, "today's weather lookup failed", e)
        null
    }
}
