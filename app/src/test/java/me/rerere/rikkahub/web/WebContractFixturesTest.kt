package me.rerere.rikkahub.web

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B8c WT2: what the server sends is exactly what the web companion's fixtures say (the JSON files
 * in `web-ui/test/fixtures/contract`; the web's tests parse each one with its schemas and check
 * every part and annotation is drawn). A change to a DTO fails here until the fixtures are written
 * again and reviewed: run this class with the environment variable `WEB_CONTRACT_WRITE=1` and
 * `--rerun`, review the diff, then `pnpm test` in web-ui.
 */
class WebContractFixturesTest {

    @Test
    fun `every body the browser reads matches its committed fixture`() {
        val fixtures = ContractKitchenSink.fixtures()
        if (WebContract.writing) fixtures.forEach { (name, json) -> WebContract.write(name, json) }
        val differences = fixtures.mapNotNull { (name, json) ->
            assertTrue("$name is committed", WebContract.file(name).exists())
            WebContract.difference(WebContract.read(name), json)?.let { "$name $it" }
        }
        assertEquals("rewrite the fixtures with WEB_CONTRACT_WRITE=1 and review the diff", emptyList<String>(), differences)
    }

    @Test
    fun `the kitchen sink carries every part and annotation the server can send`() {
        val (parts, annotations) = ContractKitchenSink.typesIn(ContractKitchenSink.chat, ContractKitchenSink.crewChat)
        assertEquals(ContractKitchenSink.partTypes().toSet(), parts)
        assertEquals(ContractKitchenSink.annotationTypes().toSet(), annotations)
        // And the fixture lists them for the web's renderer check.
        val constants = WebContract.read("constants.json").jsonObject
        assertEquals(ContractKitchenSink.partTypes(), (constants["partTypes"] as JsonArray).map { (it as JsonPrimitive).content })
        assertEquals(ContractKitchenSink.annotationTypes(), (constants["annotationTypes"] as JsonArray).map { (it as JsonPrimitive).content })
    }

    @Test
    fun `the comparison sees a changed value, a missing key and an extra key, and not a number's spelling`() {
        val fixture = kotlinx.serialization.json.Json.parseToJsonElement("""{"a":1,"b":[{"c":"x"}],"d":0.002}""")
        assertNull(WebContract.difference(fixture, kotlinx.serialization.json.Json.parseToJsonElement("""{"a":1.0,"b":[{"c":"x"}],"d":0.0020000000000000005}""")))
        assertEquals("$.b[0].c: \"y\", the fixture has \"x\"", WebContract.difference(fixture, kotlinx.serialization.json.Json.parseToJsonElement("""{"a":1,"b":[{"c":"y"}],"d":0.002}""")))
        assertEquals("$.d: missing", WebContract.difference(fixture, kotlinx.serialization.json.Json.parseToJsonElement("""{"a":1,"b":[{"c":"x"}]}""")))
        assertEquals("$.e: not in the fixture", WebContract.difference(fixture, kotlinx.serialization.json.Json.parseToJsonElement("""{"a":1,"b":[{"c":"x"}],"d":0.002,"e":true}""")))
    }
}
