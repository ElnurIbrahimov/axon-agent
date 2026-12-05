package me.rerere.rikkahub.data.ai.tools.local

import me.rerere.rikkahub.utils.JsonInstant
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Brief round — pure-JVM coverage for the keyless weather tool: URL builders, WMO code
 * mapping, geocode parsing, and the two-payload envelope.
 */
class WeatherToolTest {

    @Test
    fun `geocode url encodes the city`() {
        assertTrue(buildGeocodeUrl("Baku").contains("name=Baku"))
        assertTrue(buildGeocodeUrl("New York").contains("name=New+York"))
        assertTrue(buildGeocodeUrl("  Baku  ").contains("name=Baku"))
    }

    @Test
    fun `forecast url clamps days and asks for auto timezone`() {
        assertTrue(buildForecastUrl(40.4, 49.9, 99).contains("forecast_days=7"))
        assertTrue(buildForecastUrl(40.4, 49.9, 0).contains("forecast_days=1"))
        assertTrue(buildForecastUrl(40.4, 49.9, 1).contains("timezone=auto"))
        assertTrue(buildForecastUrl(40.4, 49.9, 3).contains("latitude=40.4"))
    }

    @Test
    fun `wmo codes map to readable conditions`() {
        assertEquals("Clear sky", mapWeatherCode(0))
        assertEquals("Overcast", mapWeatherCode(3))
        assertEquals("Rain", mapWeatherCode(61))
        assertEquals("Snow", mapWeatherCode(75))
        assertEquals("Thunderstorm", mapWeatherCode(95))
        assertEquals("Weather code 42", mapWeatherCode(42))
    }

    @Test
    fun `geocode parse extracts first match and rejects empty results`() {
        val hit = geocodeCoords(
            """{"results":[{"name":"Baku","latitude":40.4,"longitude":49.9}]}"""
        )
        assertEquals(40.4, hit!!.latitude, 0.001)
        assertEquals(49.9, hit.longitude, 0.001)
        assertNull(geocodeCoords("""{"results":[]}"""))
        assertNull(geocodeCoords("not json"))
    }

    @Test
    fun `envelope carries location current and daily entries`() {
        val geo = """{"results":[{"name":"Baku","country":"Azerbaijan","latitude":40.4,"longitude":49.9}]}"""
        val forecast = """
            {
              "current": {"temperature_2m": 22.5, "apparent_temperature": 21.0,
                           "weather_code": 61, "relative_humidity_2m": 55, "wind_speed_10m": 12.3},
              "daily": {"time": ["2026-10-04", "2026-10-05"],
                        "weather_code": [61, 0],
                        "temperature_2m_max": [24.1, 26.0],
                        "temperature_2m_min": [15.2, 16.4],
                        "precipitation_probability_max": [80, 5]}
            }
        """.trimIndent()

        val envelope = weatherEnvelope(geo, forecast, days = 2)!!
        val obj = JsonInstant.parseToJsonElement(envelope).jsonObject
        assertEquals("Baku, Azerbaijan", obj["location"]!!.jsonPrimitive.content)
        val current = obj["current"]!!.jsonObject
        assertEquals(22.5, current["temperature_c"]!!.jsonPrimitive.doubleOrNull!!, 0.001)
        assertEquals("Rain", current["condition"]!!.jsonPrimitive.content)
        val daily = obj["daily"]!!.let { it as kotlinx.serialization.json.JsonArray }
        assertEquals(2, daily.size)
        val day0 = daily[0].jsonObject
        assertEquals("2026-10-04", day0["date"]!!.jsonPrimitive.content)
        assertEquals("Rain", day0["condition"]!!.jsonPrimitive.content)
        assertEquals(80, day0["precip_probability"]!!.jsonPrimitive.intOrNull)
    }

    @Test
    fun `envelope rejects payloads missing the needed fields`() {
        assertNull(weatherEnvelope("""{"results":[]}""", """{"daily":{"time":[]}}""", 1))
        assertNull(weatherEnvelope("{}", "{}", 1))
    }
}
