package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Brief round — keyless weather via Open-Meteo (no API key, free tier, no account).
 * Feeds the daily brief and answers "what's the weather" directly. Fixed destinations
 * only, so it carries no approval gate and stays allowed in headless runs (unlike the
 * arbitrary-URL egress tools).
 *
 * Two hops: geocoding (city name -> lat/lon) then forecast. Both pure URL builders and
 * the two parsers are extracted for plain-JVM tests; the network hop is a thin wrapper.
 */

internal const val WEATHER_GEOCODE_ENDPOINT = "https://geocoding-api.open-meteo.com/v1/search"
internal const val WEATHER_FORECAST_ENDPOINT = "https://api.open-meteo.com/v1/forecast"

internal fun buildGeocodeUrl(location: String): String =
    "$WEATHER_GEOCODE_ENDPOINT?name=${URLEncoder.encode(location.trim(), "UTF-8")}&count=1&language=en&format=json"

internal fun buildForecastUrl(latitude: Double, longitude: Double, days: Int): String {
    val d = days.coerceIn(1, 7)
    return "$WEATHER_FORECAST_ENDPOINT?latitude=$latitude&longitude=$longitude" +
        "&current=temperature_2m,apparent_temperature,weather_code,relative_humidity_2m,wind_speed_10m" +
        "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
        "&timezone=auto&forecast_days=$d"
}

/** WMO weather interpretation codes as used by Open-Meteo. */
internal fun mapWeatherCode(code: Int): String = when (code) {
    0 -> "Clear sky"
    1 -> "Mainly clear"
    2 -> "Partly cloudy"
    3 -> "Overcast"
    45, 48 -> "Fog"
    51, 53, 55 -> "Drizzle"
    56, 57 -> "Freezing drizzle"
    61, 63, 65 -> "Rain"
    66, 67 -> "Freezing rain"
    71, 73, 75 -> "Snow"
    77 -> "Snow grains"
    80, 81, 82 -> "Rain showers"
    85, 86 -> "Snow showers"
    95 -> "Thunderstorm"
    96, 99 -> "Thunderstorm with hail"
    else -> "Weather code $code"
}

internal data class GeoPoint(val latitude: Double, val longitude: Double)

/** Pure: first geocoding match -> coordinates. Null when there is no usable match. */
internal fun geocodeCoords(geocodeJson: String): GeoPoint? {
    val first = runCatching {
        JsonInstant.parseToJsonElement(geocodeJson).jsonObject["results"]?.jsonArray?.firstOrNull()?.jsonObject
    }.getOrNull() ?: return null
    val lat = first["latitude"]?.jsonPrimitive?.doubleOrNull ?: return null
    val lon = first["longitude"]?.jsonPrimitive?.doubleOrNull ?: return null
    return GeoPoint(lat, lon)
}

/**
 * Pure: turn the two Open-Meteo payloads into the tool's result envelope. Null when
 * either payload is missing the fields the brief needs (caller maps that to an error).
 */
internal fun weatherEnvelope(geocodeJson: String, forecastJson: String, days: Int): String? {
    val geo = runCatching {
        JsonInstant.parseToJsonElement(geocodeJson).jsonObject["results"]?.jsonArray?.firstOrNull()?.jsonObject
    }.getOrNull() ?: return null
    val name = geo["name"]?.jsonPrimitive?.contentOrNull ?: return null
    val country = geo["country"]?.jsonPrimitive?.contentOrNull

    val fc = runCatching { JsonInstant.parseToJsonElement(forecastJson).jsonObject }.getOrNull() ?: return null
    val current = fc["current"]?.jsonObject
    val dailyObj = fc["daily"]?.jsonObject ?: return null
    val dates = dailyObj["time"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: return null
    val codes = dailyObj["weather_code"]?.jsonArray?.map { it.jsonPrimitive.intOrNull }
    val maxs = dailyObj["temperature_2m_max"]?.jsonArray?.map { it.jsonPrimitive.doubleOrNull }
    val mins = dailyObj["temperature_2m_min"]?.jsonArray?.map { it.jsonPrimitive.doubleOrNull }
    val precs = dailyObj["precipitation_probability_max"]?.jsonArray?.map { it.jsonPrimitive.intOrNull }

    return buildJsonObject {
        put("location", country?.let { "$name, $it" } ?: name)
        if (current != null) {
            put("current", buildJsonObject {
                current["temperature_2m"]?.jsonPrimitive?.doubleOrNull?.let { v -> put("temperature_c", v) }
                current["apparent_temperature"]?.jsonPrimitive?.doubleOrNull?.let { v -> put("feels_like_c", v) }
                current["weather_code"]?.jsonPrimitive?.intOrNull?.let { v -> put("condition", mapWeatherCode(v)) }
                current["relative_humidity_2m"]?.jsonPrimitive?.intOrNull?.let { v -> put("humidity_percent", v) }
                current["wind_speed_10m"]?.jsonPrimitive?.doubleOrNull?.let { v -> put("wind_kmh", v) }
            })
        }
        put("daily", buildJsonArray {
            for (i in dates.indices) {
                add(buildJsonObject {
                    put("date", dates[i])
                    codes?.getOrNull(i)?.let { c -> put("condition", mapWeatherCode(c)) }
                    maxs?.getOrNull(i)?.let { v -> put("max_c", v) }
                    mins?.getOrNull(i)?.let { v -> put("min_c", v) }
                    precs?.getOrNull(i)?.let { v -> put("precip_probability", v) }
                })
            }
        })
    }.toString()
}

private fun weatherError(code: String, message: String): List<UIMessagePart> =
    listOf(UIMessagePart.Text(buildJsonObject {
        put("error", code)
        put("message", message)
    }.toString()))

fun weatherTool(okHttpClient: OkHttpClient): Tool = Tool(
    name = "get_weather",
    parallelSafe = true,
    description = """
        Get current weather and a short forecast for a city. Keyless provider (Open-Meteo,
        no API key needed). Use for weather questions, morning-brief context, or trip
        planning. 'location' is a free-form city name; 'days' controls the forecast length
        (1-7, default 1).
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("location", buildJsonObject {
                    put("type", "string")
                    put("description", "City name, e.g. 'Baku' or 'New York'.")
                })
                put("days", buildJsonObject {
                    put("type", "integer")
                    put("description", "Forecast length in days, 1-7. Default 1 (today only).")
                })
            },
            required = listOf("location"),
        )
    },
    execute = { args ->
        val params = args.jsonObject
        val location = params["location"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return@Tool weatherError("missing_location", "location is required.")
        val days = params["days"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()?.coerceIn(1, 7) ?: 1

        val client = okHttpClient.newBuilder()
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
        try {
            val geocodeText = client.newCall(Request.Builder().url(buildGeocodeUrl(location)).build())
                .execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@Tool weatherError("geocode_failed", "Geocoding failed (HTTP ${resp.code}).")
                    }
                    resp.body?.string().orEmpty().take(200_000)
                }
            val point = geocodeCoords(geocodeText)
                ?: return@Tool weatherError("location_not_found", "No geocoding match for '$location'.")

            val forecastText = client.newCall(
                Request.Builder().url(buildForecastUrl(point.latitude, point.longitude, days)).build()
            ).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@Tool weatherError("forecast_failed", "Forecast failed (HTTP ${resp.code}).")
                }
                resp.body?.string().orEmpty().take(200_000)
            }

            val envelope = weatherEnvelope(geocodeText, forecastText, days)
                ?: return@Tool weatherError("parse_failed", "Weather provider returned an unexpected payload.")
            listOf(UIMessagePart.Text(envelope))
        } catch (e: IOException) {
            weatherError("network_error", "Weather lookup failed: ${e.message ?: "network error"}")
        }
    },
)
